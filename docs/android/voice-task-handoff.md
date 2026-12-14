# Realtime voice task handoff

Use an ordinary Agent conversation. To include files, add them to the composer
before opening realtime voice. Ask for a specific action on the phone or paired
computer, select the intended computer if prompted, then review the proposed
goal. For a desktop or background task, opt in to each draft attachment on
the phone. Unchecked items stay in the composer. No file choices are offered
for phone-only proposals.

## Authority and lifetime

- A paired Link session negotiates the call. A voice client supporting both
  written answers and tasks advertises `display_text` and `agent_tasks`.
  Meeting mode does not register these tools. Caption text is not a command.
- `galaxyssi_show_text` requests a visible answer, not execution. The phone
  acknowledges a visible row in the focused live dialog, not merely a message
  received over Link. Losing focus to a review dialog can delay that receipt.
- `galaxyssi_propose_task` accepts a plain goal and target, not a file path,
  contact, permission, or command envelope. Its tool response says only that a
  proposal was sent for review. Closing or pausing before admission dismisses
  an outstanding review. An admitted turn is owned by the Agent supervisor;
  hanging up does not request cancellation. Additional Agent approvals are
  handled in the original chat.
- The paired Codex planner stays bound to the reviewed computer even for a
  phone action. The target limits the available native tool catalog. A failed
  binding check must not route the request to another computer. The initial
  voice turn does not import earlier captions, implicit images, or retrieved
  knowledge. Selected files are staged and checked against the per-turn
  manifest before the regular attachment transport runs. Image transport
  can still apply the normal image encoding policy.
- Task replies and file previews are rendered locally. The speech status
  channel uses a proposal ID and fixed states, not file contents or the
  returned text. A reply notice is not a claim of successful execution.

## Continuing with a team

For an Agent or Desktop proposal with no draft files, the phone can choose
**Run as a team** instead of direct submission. This does not grant the voice
model a team tool. Only the second local review can create the team. It names
the call's paired Desktop, exact Codex model, effort, objective and permissions.
Manual selections must match the peer. Automatic selection resolves an
advertised model on that peer; missing capabilities, stale configuration,
ineligible chats or a changed route fail without a fallback submission.

The phone opens a separate two-member research run without the source transcript
or draft. It reuses the normal collaboration supervisor, continuation and
acceptance checks. The team stays in its own chat after hangup; tapping its
live status returns to that chat. The voice observer reads only the hydrated
projection for the admitted chat, team, supervisor run and turn. It ignores
older or unrelated snapshots. A completed batch with more work is not goal
completion. Only a successful run with host-verified `achieved` can show the
verified label. The speech channel receives the existing generic notification,
not team content.

## Foreground window review

The Android tool `galaxyssi.desktop.window.review` is available to ordinary
Agent turns and approved Agent/Desktop voice turns. It uses the signed
`desktop_executor_request` channel, not a generic full-access tool call.
The chat must be visible and unlocked. A phone-only turn cannot use it.
Both desktop control and native tool scopes are required. An older PC
without `desktop.window.review` is not eligible.

1. The user selects a PC (voice turns remain pinned to their original PC).
   The PC returns only a foreground title and an opaque session-bound token.
2. The user permits a phone preview. Windows renders just that window;
   no screen crop, global mouse movement, activation or display fallback.
3. For a scroll, the user reviews that frame and approves one direction.
   The PC checks authorization, expiry, foreground identity and a fresh JPEG
   digest before sending one wheel message. A new frame is evidence of visual
   change only. Losing the reply is not evidence that retrying is safe.
4. A separate phone decision shares just the final image with the current
   Agent turn and its model. Declining this does not undo an approved scroll.
   Preview pixels are excluded from the durable Desktop audit and the
   general phone remote-control screenshot cache. Approved attachments use
   the ordinary private attachment store.

Each preview step expires in 45 seconds on the PC; each phone decision or
receipt wait is bounded to 30 seconds. These bounds do not limit the duration
of the parent task. Changing foreground, resizing, or animated content can
invalidate the preview. A window that does not render through PrintWindow
or accept a wheel message is not supported; never substitute global input.

## Isolated checks

Run from the checkout with matching debug and instrumentation APKs installed
on a dedicated, unlocked Android device. Instrumentation restarts the app.
Keep GalaxySSI or the launcher foreground. The following example uses
PowerShell and the default ADB port; specify `--port` for another ADB server.

```powershell
python -B tools/dev/test-android-voice-file-interop.py --serial $serial
```

The test uses ADB only to relay synthetic Link payloads. Android stages a
three-byte file, creates a manifest and chunk, and Desktop verifies and resolves
them in a temporary workspace. Wrong route, conversation, turn, task and digest
must fail. Desktop returns a transformed file with the production artifact
encoder. Android checks its digest before acknowledging it. This does not
test a public broker, a live model, microphone audio or real user documents.

Run `test_desktop_control` for the authorization and signed-receipt path
with a fake window provider. `WindowReviewDeviceTest` exercises the Android
review state machine with synthetic images and simulated decisions; it
does not drive the Windows desktop, the live broker or the model.

Targeted methods in `MeetingCaptionsDeviceTest`:

- `voiceFileSnapshotDoesNotFollowSourceChanges`: staged bytes, size mismatch,
  scope restrictions.
- `voiceTasksPinPlannerAndRestrictTargets`: no planner fallback and separate
  phone and desktop tool inventories.
- `voiceTasksRequireConfirmationAndSurviveHangup`: simulated task client,
  review, pairing loss, opt-in files, stale drafts, progress, delayed file card,
  and the cancellation predicate after hangup.
- `writtenReceiptWaitsUntilReviewReleasesFocus` and
  `liveVoiceSwitchesPeersAndKeepsBothSidesWithoutUnpausing`: display receipts,
  scene isolation and a private test transcript.

A live acceptance run still needs two paired endpoints, an authorized synthetic
call, a real task receipt and a returned file opened from the original turn.
Check the provider, target and turn on both sides. Repeat with the call closed
before completion, and verify the next call never announces the old result.
