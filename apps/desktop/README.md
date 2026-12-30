# GalaxySSI Desktop

GalaxySSI Desktop is an Electron connector that pairs the mobile app with local agents, local models, custom CLI tools, and MCP wrappers.

## Multiple computers and coding agents

Scan each computer's pairing QR separately in the Android app. In the Agent
model picker, the Desktop tab groups agents by computer. Duplicate computer
names include a short device suffix. Choosing an agent pins that computer and
agent for the conversation; choosing Auto restores resource selection. Auto
considers task capabilities, pairing, health, load and the existing budget
and privacy policies. It does not broadcast a request to all computers.

Each Desktop sends its own worker capacity on status changes and a small
non-durable heartbeat when the catalog is unchanged (normally every minute).
The phone treats a missing heartbeat for more than three default intervals
as disconnected after the first sample. Older Desktops retain their existing
status timeout. A worker slot is not a guarantee of provider quota or login.

Install and authenticate the desired tools separately on each computer.
Make their executables available to Desktop, or configure the commands in
Desktop settings. The following ACP commands are tried for compatible requests;
print mode is also available when ACP is not configured or cannot start.

| Agent | ACP | CLI |
| --- | --- | --- |
| [Google Antigravity](https://antigravity.google/docs/cli/reference/) | `agy acp` | `agy -p {prompt}` |
| [Grok Build](https://docs.grok.com/build/cli/headless-scripting) | `grok agent stdio` | `grok -p {prompt}` |
| [Claude Code](https://code.claude.com/docs/en/cli-reference) | `claude-agent-acp` (optional adapter) | `claude -p` (stdin) |

Antigravity is distinct from Gemini CLI. On Windows, use native executables
for Antigravity and Grok print mode, not shell scripts. Detection verifies
command availability; sign-in and account limits are handled by each tool.

Remote control uses the same paired-computer list and separate authorizations.
Use **More > Switch computer** in the remote viewer to leave the current
stream and pick another computer without unpairing.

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

