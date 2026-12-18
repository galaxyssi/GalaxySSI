const fs = require("node:fs");
const path = require("node:path");

function backendEnv(source, python, profile, smoke) {
  const env = { ...source };
  const paths = Object.keys(env).find(key => key.toUpperCase() === "PATH");
  const entries = (env[paths] || "").split(path.delimiter).filter(entry =>
    entry && !/[\\/]hermes(?:-agent)?[\\/]/i.test(entry));
  for (const key of Object.keys(env)) {
    if (/^(PATH|PYTHON.*|VIRTUAL_ENV.*|HERMES_.*|GALAXYSSI_(TEST_ROOT|DATABASE_PATH|SIGNAL_STORE_PATH|LINK_(PORT|STORE_PATH|STORAGE_KEY|TOKEN|SIDECAR_SCRIPT)))$/i.test(key)) {
      delete env[key];
    }
  }
  env.PATH = [path.dirname(python), ...entries].join(path.delimiter);
  env.PYTHONNOUSERSITE = "1";
  env.GALAXYSSI_DESKTOP_MANAGED = "1";
  env.GALAXYSSI_DISABLE_HERMES = "1";
  env.GALAXYSSI_DATA_DIR = path.join(profile, "runtime");
  if (smoke) {
    const root = path.resolve(profile, "..");
    Object.assign(env, {
      GALAXYSSI_DISABLE_EXTERNAL_SERVICES: "1", GALAXYSSI_STATE_DIR: root,
      GALAXYSSI_WORKSPACE_ROOT: path.join(root, "workspace"), GALAXYSSI_LINK_PORT: "0",
      CODEX_HOME: path.join(root, "codex"), HOME: path.join(root, "home"),
      USERPROFILE: path.join(root, "home"), APPDATA: path.join(root, "roaming"),
      LOCALAPPDATA: path.join(root, "local")
    });
    delete env.GALAXYSSI_SOURCE_ROOT;
    delete env.GALAXYSSI_CONFIG_PATH;
  }
  return env;
}

// Keep the pre-rotation incident log for local diagnosis, outside the rolling set.
function backendLogger(file, limit = 8 * 1024 * 1024) {
  let warned = false;
  return chunk => {
    try {
      const size = fs.statSync(file, { throwIfNoEntry: false })?.size || 0;
      if (size > limit) {
        fs.renameSync(file, file + ".legacy-" + Date.now());
      } else if (size + chunk.length > limit) {
        for (let i = 2; i >= 0; i--) {
          const from = i ? file + "." + i : file;
          if (fs.existsSync(from)) fs.renameSync(from, file + "." + (i + 1));
        }
      }
      fs.appendFileSync(file, chunk.subarray(-limit), { mode: 0o600 });
    } catch (error) {
      if (!warned) console.warn("Backend logging unavailable:", error.code);
      warned = true;
    }
  };
}

module.exports = { backendEnv, backendLogger };
