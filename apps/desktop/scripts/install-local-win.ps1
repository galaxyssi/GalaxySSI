# Install the staged Windows build at a stable executable path. Firewall
# decisions and user shortcuts belong to this path, not to a build directory.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$version = (Get-Content -LiteralPath (Join-Path $root 'package.json') -Raw | ConvertFrom-Json).version
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw 'Invalid desktop version' }
$source = Join-Path $root "dist\GalaxySSI Desktop-win-x64-$version"
$name = 'GalaxySSI Desktop'
$programs = Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'Programs'
$target = Join-Path $programs $name
$staging = Join-Path $programs "$name.staging-$([guid]::NewGuid().ToString('N'))"

function Check-Desktop([string]$path, [string]$expectedVersion) {
    $folder = Get-Item -LiteralPath $path
    if (!$folder.PSIsContainer -or $folder.FullName -ne $path -or
        ($folder.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw "Invalid directory: $path" }
    $manifest = Get-Content -LiteralPath (Join-Path $path 'resources\app\package.json') -Raw | ConvertFrom-Json
    $exe = Get-Item -LiteralPath (Join-Path $path "$name.exe")
    if ($manifest.name -ne 'galaxyssi-desktop' -or $manifest.main -ne 'src/main.js') {
        throw "Not a GalaxySSI Desktop installation: $path"
    }
    if ($expectedVersion -and ($manifest.version -ne $expectedVersion -or
        $exe.VersionInfo.ProductVersion -ne $expectedVersion)) { throw "Unexpected version: $path" }
}

Check-Desktop $source $version
if (!(Test-Path -LiteralPath $programs)) { New-Item -ItemType Directory -Path $programs | Out-Null }
if ((Get-Item -LiteralPath $programs).Attributes -band [IO.FileAttributes]::ReparsePoint) {
    throw 'Unexpected Programs directory link'
}
if (Test-Path -LiteralPath $target) {
    Check-Desktop $target
    if (Get-Process -Name $name -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq (Join-Path $target "$name.exe") }) {
        throw 'Close the installed GalaxySSI Desktop before upgrading.'
    }
}
Copy-Item -LiteralPath $source -Destination $staging -Recurse
Check-Desktop $staging $version
$previous = $null
if (Test-Path -LiteralPath $target) {
    Check-Desktop $target
    $backup = "$name.backup-$(Get-Date -Format yyyyMMdd-HHmmss)"
    Rename-Item -LiteralPath $target -NewName $backup
    $previous = Join-Path $programs $backup
}
try {
    Rename-Item -LiteralPath $staging -NewName $name
} catch {
    if ($previous -and !(Test-Path -LiteralPath $target)) {
        Check-Desktop $previous
        Rename-Item -LiteralPath $previous -NewName $name
    }
    throw
}
Write-Output "Installed $name $version at $target"
if ($previous) { Write-Output "Previous installation: $previous" }
