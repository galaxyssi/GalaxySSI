# GalaxySSI Desktop

GalaxySSI Desktop is an Electron connector that pairs the mobile app with local agents, local models, custom CLI tools, and MCP wrappers.

## Optional local Codex listener (Windows)

Use the official Codex executable under the same Windows account and Codex home.
Run this in PowerShell and leave it running:

```powershell
codex.exe app-server --listen unix://
```

In a second terminal, use `codex.exe resume --remote unix://` and select the
existing thread. Do not reopen a thread that another process is actively writing.
Starting a standalone listener does not attach it to a running Codex GUI.
Stop the foreground listener with Ctrl+C when idle.

For a paired phone's native thread, Desktop tries the default local control socket
on each send. Only a matching, already loaded thread can receive a direct turn.
No listener or no loaded match means the verified GUI editor is used. Busy threads
queue. After submission, Desktop checks the original thread for a new matching user
message; an uncertain acknowledgement never triggers a second send. Dot and
GalaxySSI-private chats keep their own transports.

## Development

```bash
npm install
npm run check
npm run smoke
```

## Package for Windows

```bash
npm run package:win:python
npm run smoke:packaged
```

The packaged app is written to:

```text
dist/GalaxySSI Desktop-win-x64/
```

## Layout

```text
src/                         Electron main process, preload, and renderer
scripts/                     Checks, smoke tests, and packaging scripts
core/galaxyssi-link/backend  FastAPI backend, MQTT bridge, STT bridge, and sidecar launcher
assets/                      Desktop icons and brand assets
docs/                        Desktop connector notes
```

## Pairing Route

The mobile pairing route is:

```text
/galaxyssi/verify
```

