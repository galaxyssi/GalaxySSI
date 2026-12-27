const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { execFileSync } = require("node:child_process");
const { acquireGalaxySSILock } = require("./smoke-lock");
const { resourceMetadata, findResourceTool, applyExecutableResources } = require("./windows-exe-resources");

const root = path.resolve(__dirname, "..");
const packageMetadata = JSON.parse(fs.readFileSync(path.join(root, "package.json"), "utf8"));
const expectedResources = resourceMetadata(packageMetadata.version);
const rcedit = findResourceTool(root);
const workspaceRoot = path.resolve(root, "..");
const electronDist = path.dirname(require("electron"));
const electronVersion = fs.readFileSync(path.join(electronDist, "version"), "utf8").trim().replace(/^v/, "");
if (electronVersion !== packageMetadata.devDependencies.electron) {
  throw new Error("Electron runtime version mismatch. Run npm ci in apps/desktop before packaging.");
}
const backendSrc = path.join(root, "core", "galaxyssi-link", "backend");
const outRoot = path.join(root, "dist");
const appName = "GalaxySSI Desktop";
const sideBySide = process.argv.includes("--side-by-side");
const packageDir = path.join(outRoot, `${appName}-win-x64` + (sideBySide ? "-" + packageMetadata.version : ""));
const resourcesDir = path.join(packageDir, "resources");
const appDir = path.join(resourcesDir, "app");
const packagedBackendDir = path.join(resourcesDir, "galaxyssi-link", "backend");
const bundledPythonDir = path.join(resourcesDir, "python", "venv");
const runtimePythonDir = path.join(root, ".runtime-python", "venv");
const bundlePython = process.argv.includes("--bundle-python") || !process.argv.includes("--without-python");
const releaseLock = acquireGalaxySSILock(bundlePython ? "package:win:python" : "package:win");
const sidecarDir = path.join(backendSrc, "signal_sidecar");
const sidecarRuntimeName = "galaxyssi-link-sidecar";
const sidecarRuntimeDir = path.join(sidecarDir, "build", "install", sidecarRuntimeName);
const backendDataEntries = ["web_source_sites.tsv", "research_contract"];

process.on("exit", releaseLock);

const backendEntries = [
  ...fs.readdirSync(backendSrc, { withFileTypes: true })
    .filter((entry) => (
      entry.isFile() && entry.name.endsWith(".py") && !entry.name.startsWith("test_")
    ) || (
      entry.isDirectory()
      && !entry.name.startsWith("test_")
      && fs.existsSync(path.join(backendSrc, entry.name, "__init__.py"))
    ))
    .map((entry) => entry.name)
    .sort(),
  ...backendDataEntries,
  "requirements.txt"
];

function copyRecursive(src, dest, options = {}) {
  const stat = fs.statSync(src);
  if (stat.isDirectory()) {
    fs.mkdirSync(dest, { recursive: true });
    for (const entry of fs.readdirSync(src)) {
      if (options.ignore?.(path.join(src, entry), entry)) continue;
      copyRecursive(path.join(src, entry), path.join(dest, entry), options);
    }
    return;
  }
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  fs.copyFileSync(src, dest);
}

function removeIfExists(target) {
  const retryable = new Set(["EBUSY", "ENOTEMPTY", "EPERM"]);
  for (let attempt = 0; attempt < 20; attempt += 1) {
    try {
      fs.rmSync(target, { recursive: true, force: true });
      return;
    } catch (error) {
      if (!retryable.has(error.code) || attempt === 19) throw error;
      Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 500);
    }
  }
}

function stopPackagedProcesses() {
  if (process.platform !== "win32" || !fs.existsSync(packageDir)) return;
  const escapedPackageDir = packageDir.replace(/'/g, "''");
  const script = `
    $target = '${escapedPackageDir}'
    $names = @('GalaxySSI Desktop.exe', 'python.exe', 'pythonw.exe', 'java.exe', 'cmd.exe')
    $stopped = [System.Collections.Generic.HashSet[int]]::new()
    for ($attempt = 0; $attempt -lt 20; $attempt += 1) {
      $processes = @(Get-CimInstance Win32_Process | Where-Object {
        ($_.ExecutablePath -and $_.ExecutablePath -like "$target*") -or
        ($_.Name -in $names -and $_.CommandLine -and $_.CommandLine -like "*$target*")
      })
      if ($processes.Count -eq 0) { break }
      foreach ($process in $processes) {
        [void]$stopped.Add([int]$process.ProcessId)
        Stop-Process -Id $process.ProcessId -Force -ErrorAction SilentlyContinue
      }
      Start-Sleep -Milliseconds 500
    }
    $remaining = @(Get-CimInstance Win32_Process | Where-Object {
      ($_.ExecutablePath -and $_.ExecutablePath -like "$target*") -or
      ($_.Name -in $names -and $_.CommandLine -and $_.CommandLine -like "*$target*")
    })
    if ($remaining.Count -gt 0) {
      Write-Error "Packaged GalaxySSI process tree did not stop: $($remaining.ProcessId -join ',')"
      exit 1
    }
    if ($stopped.Count -gt 0) { Write-Output ((@($stopped) | Sort-Object) -join ',') }
  `;
  const stopped = execFileSync(
    "powershell.exe",
    ["-NoProfile", "-NonInteractive", "-Command", script],
    { encoding: "utf8", windowsHide: true }
  ).trim();
  if (stopped) {
    console.log(`Stopped packaged GalaxySSI Desktop process tree: ${stopped}`);
  }
}

function writeJson(target, data) {
  fs.mkdirSync(path.dirname(target), { recursive: true });
  fs.writeFileSync(target, `${JSON.stringify(data, null, 2)}\n`, "utf8");
}

function requirePath(target, label) {
  if (!fs.existsSync(target)) {
    throw new Error(`${label} not found: ${target}`);
  }
}

function run(command, args, options = {}) {
  execFileSync(command, args, {
    cwd: options.cwd || root,
    stdio: options.stdio || "inherit",
    windowsHide: true
  });
}

function findPythonExecutable() {
  const seed = process.env.GALAXYSSI_PYTHON;
  if (seed && (!path.isAbsolute(seed) || !fs.existsSync(seed))) {
    throw new Error("GALAXYSSI_PYTHON must be an absolute path to a Python installation.");
  }
  return seed || "py";
}

function findGradleCommand() {
  const wrapper = path.join(workspaceRoot, "android", process.platform === "win32" ? "gradlew.bat" : "gradlew");
  if (fs.existsSync(wrapper)) return wrapper;
  return process.platform === "win32" ? "gradle.bat" : "gradle";
}

function runGradle(args, options = {}) {
  const gradle = findGradleCommand();
  if (process.platform === "win32") {
    run(process.env.ComSpec || "cmd.exe", ["/d", "/c", "call", gradle, ...args], options);
    return;
  }
  run(gradle, args, options);
}

function ensureSignalSidecarRuntime() {
  console.log("Synchronizing GalaxySSI Link sidecar runtime...");
  runGradle(["-p", sidecarDir, "installDist", "--no-daemon"], { cwd: workspaceRoot });
}

function pythonCanImportBackendDeps(pythonExe) {
  try {
    const config = fs.readFileSync(path.resolve(pythonExe, "../../pyvenv.cfg"), "utf8");
    if (!/^include-system-site-packages\s*=\s*false\s*$/im.test(config)
        || /[\\/]hermes(?:-agent)?[\\/]/i.test(config + pythonExe)) return false;
    execFileSync(
      pythonExe,
      ["-c", "import fastapi, json5, multipart, uvicorn, sqlalchemy, websockets, paho.mqtt.client, qrcode, yaml, markdown_it, docx, pptx, openpyxl, xlsxwriter, faster_whisper, pypdf, pyaudiowpatch; from crypto_runtime_check import check; check(); assert (7, 4) <= tuple(map(int, pypdf.__version__.split('.')[:2])) < (8, 0)"],
      { cwd: backendSrc, stdio: "ignore", windowsHide: true }
    );
    return true;
  } catch {
    return false;
  }
}

function ensureRuntimePythonVenv() {
  if (process.env.GALAXYSSI_PYTHON_VENV) {
    if (!pythonCanImportBackendDeps(path.join(process.env.GALAXYSSI_PYTHON_VENV, "Scripts", "python.exe"))) {
      throw new Error("GALAXYSSI_PYTHON_VENV does not satisfy the backend dependencies.");
    }
    return process.env.GALAXYSSI_PYTHON_VENV;
  }

  const runtimePython = path.join(runtimePythonDir, "Scripts", "python.exe");
  if (!fs.existsSync(runtimePython)) {
    const seedPython = findPythonExecutable();
    if (!seedPython) {
      throw new Error("Python not found. Set GALAXYSSI_PYTHON or install Python 3.");
    }
    console.log(`Creating slim backend Python venv with ${seedPython}...`);
    run(seedPython, [...(seedPython === "py" ? ["-3"] : []), "-I", "-m", "venv", runtimePythonDir]);
  }

  if (!pythonCanImportBackendDeps(runtimePython)) {
    const config = fs.readFileSync(path.join(runtimePythonDir, "pyvenv.cfg"), "utf8");
    if (!/^include-system-site-packages\s*=\s*false\s*$/im.test(config) || /[\\/]hermes(?:-agent)?[\\/]/i.test(config)) {
      throw new Error("Recreate .runtime-python/venv using a standalone Python installation.");
    }
    console.log("Installing backend dependencies into slim Python venv...");
    run(runtimePython, ["-m", "pip", "install", "--upgrade", "pip"]);
    run(runtimePython, ["-I", "-m", "pip", "install", "-r", path.join(backendSrc, "requirements.txt")]);
    if (!pythonCanImportBackendDeps(runtimePython)) throw new Error("Backend dependency verification failed");
  }

  return runtimePythonDir;
}

requirePath(path.join(electronDist, "electron.exe"), "Electron runtime executable");
run(process.execPath, ["--check", path.join(root, "src", "main.js")]);
run(process.execPath, ["--check", path.join(root, "src", "renderer", "workspace.js")]);
requirePath(backendSrc, "GalaxySSI backend");
ensureSignalSidecarRuntime();
requirePath(sidecarRuntimeDir, "GalaxySSI Link sidecar runtime");
const pythonVenvSrc = bundlePython ? ensureRuntimePythonVenv() : null;

if (sideBySide) {
  if (fs.existsSync(packageDir)) throw new Error("Side-by-side destination already exists: " + packageDir);
} else {
  stopPackagedProcesses();
  removeIfExists(packageDir);
}
fs.mkdirSync(packageDir, { recursive: true });

copyRecursive(electronDist, packageDir, {
  ignore: (_full, entry) => entry === "default_app.asar"
});

const electronExe = path.join(packageDir, "electron.exe");
const signalExe = path.join(packageDir, `${appName}.exe`);
if (fs.existsSync(electronExe)) {
  fs.renameSync(electronExe, signalExe);
}
requirePath(signalExe, "Packaged GalaxySSI executable");

copyRecursive(path.join(root, "src"), path.join(appDir, "src"));
for (const file of ["dist/umd/t2cn.js", "package.json", "LICENSE", "LICENSES", "THIRD_PARTY_LICENSES.md"]) {
  const relative = path.join("node_modules", "opencc-js", file);
  copyRecursive(path.join(root, relative), path.join(appDir, relative));
}
copyRecursive(path.join(root, "assets"), path.join(appDir, "assets"));
copyRecursive(path.join(root, "scripts"), path.join(appDir, "scripts"), {
  ignore: (_full, entry) => entry === "package-win.js"
});
copyRecursive(path.join(root, "docs"), path.join(appDir, "docs"));
writeJson(path.join(appDir, "package.json"), {
  name: "galaxyssi-desktop",
  version: packageMetadata.version,
  main: "src/main.js",
  private: true,
  scripts: {
    check: "node scripts/check.js",
    "status:connectors": "node scripts/connector-status.js",
    "smoke:pairing": "node scripts/smoke-pairing.js",
    "smoke:ui": "node scripts/smoke-ui.js",
    "smoke:android-ui": "node scripts/smoke-android-ui.js",
    "smoke:android-friends": "node scripts/smoke-android-friends.js",
    "smoke:android-contact-rename": "node scripts/smoke-android-contact-rename.js",
    "smoke:android-contact-tags": "node scripts/smoke-android-contact-tags.js",
    "smoke:android-language": "node scripts/smoke-android-language.js",
    "smoke:android-cloud-models": "node scripts/smoke-android-cloud-models.js",
    "smoke:android-background": "node scripts/smoke-android-background-message.js",
    "smoke:android-agent-replies": "node scripts/smoke-android-agent-replies.js",
    "smoke:android-backup": "node scripts/smoke-android-backup-roundtrip.js",
    "smoke:android-voice-reply": "node scripts/smoke-android-voice-reply.js",
    "smoke:android-voice-settings": "node scripts/smoke-android-voice-settings.js",
    "smoke:mqtt-persistence": "node scripts/smoke-mqtt-persistence.js",
    "smoke:agent-push": "node scripts/smoke-agent-push.js",
    "smoke:voice-stt": "node scripts/smoke-voice-stt.js",
    "smoke:e2e": "node scripts/smoke-e2e.js",
    "smoke:packaged": "node scripts/smoke-packaged.js",
    smoke: "node scripts/smoke.js"
  }
});

for (const entry of backendEntries) {
  copyRecursive(path.join(backendSrc, entry), path.join(packagedBackendDir, entry), {
    ignore: (_full, name) => name === "__pycache__" || name.endsWith(".pyc")
  });
}
copyRecursive(
  sidecarRuntimeDir,
  path.join(packagedBackendDir, "signal_sidecar", "build", "install", sidecarRuntimeName)
);

if (pythonVenvSrc) {
  copyRecursive(pythonVenvSrc, bundledPythonDir, {
    ignore: (_full, entry) => entry === "__pycache__" || entry === ".pytest_cache" || entry.endsWith(".pyc")
  });
}

const iconPath = path.join(root, "assets", "galaxyssi.ico");
applyExecutableResources(rcedit, signalExe, expectedResources, fs.existsSync(iconPath) ? iconPath : undefined);

fs.writeFileSync(
  path.join(packageDir, "install-backend-deps.bat"),
  [
    "@echo off",
    "setlocal",
    "cd /d %~dp0",
    "set PYTHON_EXE=%~dp0resources\\python\\venv\\Scripts\\python.exe",
    "if not exist \"%PYTHON_EXE%\" py -3 -I -m venv \"%~dp0resources\\python\\venv\"",
    "if not exist \"%PYTHON_EXE%\" exit /b 1",
    "\"%PYTHON_EXE%\" -I -m ensurepip",
    "echo Installing GalaxySSI backend Python dependencies...",
    "\"%PYTHON_EXE%\" -m pip install -r resources\\galaxyssi-link\\backend\\requirements.txt",
    "if errorlevel 1 (",
    "  echo.",
    "  echo Failed to install backend dependencies. Install Python 3 and pip, then run this file again.",
    "  pause",
    "  exit /b 1",
    ")",
    "echo.",
    "echo Backend dependencies installed.",
    "pause",
    "endlocal"
  ].join("\r\n"),
  "utf8"
);

fs.writeFileSync(
  path.join(packageDir, "galaxyssi-notify.bat"),
  [
    "@echo off",
    "setlocal",
    "cd /d %~dp0resources\\galaxyssi-link\\backend",
    "set PYTHON_EXE=%~dp0resources\\python\\venv\\Scripts\\python.exe",
    "if not exist \"%PYTHON_EXE%\" exit /b 1",
    "\"%PYTHON_EXE%\" galaxyssi_notify.py %*",
    "exit /b %errorlevel%"
  ].join("\r\n"),
  "utf8"
);

fs.writeFileSync(
  path.join(packageDir, "README.txt"),
  [
    "GalaxySSI Desktop portable package",
    "",
    `Run \"${appName}.exe\" to start the desktop connector.`,
    "The mobile pairing route is /galaxyssi/verify.",
    "Agents can push messages with galaxyssi-notify.bat codex \"Task complete\".",
    "This package includes the Python backend source and the built Signal sidecar runtime.",
    bundlePython
      ? "This package includes a bundled Python venv for the FastAPI backend."
      : "A local Python 3 installation is still required to run the FastAPI backend.",
    "If the Runtime requirements panel reports missing Python packages, run install-backend-deps.bat.",
    ""
  ].join("\r\n"),
  "utf8"
);

console.log(`Packaged ${appName} at ${packageDir}`);
console.log(`Bundled Python: ${bundlePython ? "yes" : "no"}`);
releaseLock();
