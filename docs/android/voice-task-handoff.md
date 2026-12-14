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
