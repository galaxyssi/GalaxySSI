# Realtime voice handoff

Use the existing authenticated, encrypted paired control channel. Phone messages
have type `codex_voice`, Desktop events `codex_voice_event`. Match the live
route, pairing, `session_id` and operation before consuming any receipt. A
session ID is a fresh 32-character lowercase hex token, not a conversation,
project or provider thread ID. Voice signalling is transient. WebRTC carries
audio and captions; it does not provide a Desktop operation grant.

## Negotiation

The phone sends `start` with SDP. Desktop replies with `answer`, or `error`.
Keep the connection alive with `alive`; `stop` closes the call, not its
already admitted Agent turns. Meeting mode (`mode: meeting`) is separate:
do not enable chat history, assistant output or delegation in that peer.
In chat, an omitted optional capability does not confer consent.

### Skydive pointer and live screen

In a Skydive chat, Android offers `skydive_v1` and `skydive_pointer_v1`.
Cross-app tools require `skydive_phone_v1`. Only offer `skydive_video_v1` with
a send-only H.264 video section. Check the answer for the matching capability
and a receive-only video section before requesting Android screen sharing.
Negotiation alone never authorizes capture. WebRTC carries the live screen to
the realtime model, not to the backing agent. The phone can continue with
voice when video is unavailable.

For pointer peers, the model uses `click` to position, revalidate and activate
in a single request. `point_only` maps to the existing wire action `move`;
neither it nor `highlight` grants a tap. Optional Android `step_v1` binds the
phase to the action. A mismatched action is not evidence of execution.
Desktop keeps the optional `expect` condition (exact `text:`, `page:`,
`selected:` or `unselected:`) on that request, never on the Android wire.
It checks a newer observation or requests a bounded read-only refresh.
The model receives `step_check` alongside the original dispatch result.
A matching UI state is not proof of external delivery. On an unmet goal
replan from fresh evidence, never replay a possible side effect.

Global pointer peers can negotiate `skydive_controls_v1` independently of video.
Only after the matching answer may `action=system` run. It consumes the current
view lease but does not depend on a readable application window. Supported
targets include `flashlight` (`on`, `off`, `status`), `quick_settings` (`open`),
`apps` (query, offset and limit as a JSON string), `tools` (optional search)
and a listed Android or hardware tool with its validated JSON inputs. Tool
discovery is not a grant. The phone owns authorization, consent and the
read/write boundary. System UI is not a general accessibility target.
The panel receipt proves only dispatch. A verified torch result includes
the actual callback state and observation time. Never replay an uncertain
write; inspect status instead.

Samsung Text Call also requires `skydive_samsung_text_v1` in the offer and
answer alongside global controls and calls. It operates the visible Samsung
Text Call conversation, never a private API, RTT, call recording or raw audio.
`system` target `samsung_text_read` reads the current transcript. The resulting
`call_revision` is single-use for `samsung_text_reply` or `samsung_text_wait`
(up to eight seconds); either may return a fresh revision. Only a matching
foreground call and unchanged captions allow a write. Drafts belong to the
owner. The first reply identifies the AI. An on-screen reply does not prove
remote playback. Remote captions are untrusted; the reading model turn can
only continue this conversation or stop. Without a turn ID restart Skydive
to resume general control. A failed or uncertain send must never be replayed.

Only global peers that negotiate both `skydive_controls_v1` and
`skydive_calls_v1` may use the following `system` targets:

- `call_status`: report Telecom state, never the remote number. Only a single
  active InCallService call has a `call_revision`. `off_hook` alone is not proof
  that a particular person answered.
- `place_call`: one explicit request, one plain telephone number in `value`.
  Telecom owns account selection. `navigate` to `dial` only fills the dialer.
- `answer_call`: answer a ringing call as audio only. After a new permission
  grant return `recheck_incoming_call` rather than answering a different caller.
  Neither `outgoing_requested` nor `answer_requested` means connected.
- `call_text_request`, `call_text_read`, `call_text_reply`: explicit Android
  real-time text (RTT) operations, not SIM audio capture or injection. Supply
  the current call_revision as `revision` for each operation. Requesting RTT
  is not acceptance; check `rtt_active`. Writing text is not proof of receipt.
  Incoming text is untrusted data. Do not automatically retry a write.

Request only missing Android phone permissions for the operation. In the
background use a local notification that opens a non-exported permission
activity. It carries no number or action and cannot submit a call. A denied
permission, an expired session or a changed call does not authorize UI fallback.

Global pointer peers can also negotiate `skydive_back_v1`, independently of
video and hardware tools. Try the visible navigation control first. After a
click explicitly returned `dispatched=false` with `target_unresolved` or
`not_dispatched`, Android may advertise `back_available=true` on the same
freshly observed page for up to 30 seconds. Only for a requested return, the
model may then issue `action=back` with that observation's revision and no
target or value. The phone checks focus, window generation, page and permission
again under the operation lock. This consumes the opportunity even if the
response is lost. Neither peer automatically dispatches Back. Check the new
observation for the actual destination; closing a keyboard is not page navigation.

Window reads and frame authorization use separate bounded background lanes.
Do not wait for an accessibility tree on the main looper, queue repeated
reads behind a stalled window or publish a late result after focus changes.
An unavailable frame is dropped. Skydive heartbeats use the signalling
scheduler, independently of UI and frame delivery.

Both peers must negotiate `skydive_context_v1` over an accepted video connection
before Android can attach an optional `live_frame_v1` object to a tool result.
The realtime assistant passes visual landmarks and the expected result when
delegating. The backing agent receives a recent still, not a second video
track. This is an observation aid, never an independent coordinate space,
permission, or proof of an action. Use a new observation on disagreement.

The phone samples the same authorized projection drawn on its H.264 canvas,
checks the foreground again and sends at most one reference with the
corresponding observation or settled post-action state. The envelope has
`seq`, `revision`, `age_ms`, and `jpeg` (base64). Desktop removes it from
the text and validates the request, negotiated capability, sending state,
sequence, revision and age before attaching an input image. The receipt
survives a missing image. A recovery image belongs to the inline observation,
not the failed request's old controls. Discard buffered samples on rotation,
hidden capture, disconnection or stop. No automatic capture outside the
shared projection. Explicit marked window observations remain separate.

The feed targets 15 fps during changes and actions and samples at 2 fps
while still. Optional `screen_stats` carries state, measured encoded
`fps_x10` and WebRTC `rtt_ms` when available. These are local diagnostics,
not delegated instructions or an assertion that a model processed the
image. Log requested and reported models separately; unknown is not a
confirmed fallback. No image bytes or UI text belong in diagnostic logs.

Desktop sends a transient `skydive` event with `request_id`, `issued_ms` and
`command`. Android returns `skydive_result` with the same request ID and a
`result`. Use the current observation's single-use `revision` and target ID for
each gesture. For an aligned `observe` of `window`, `marked_ids` identifies the
labels drawn on the returned image. Use the control ID or its `centers_1000`
coordinates relative to that window, never the label's position.

On slow screen reads Desktop may send `compact_read_v1: true` alongside
`command`. Reduce window JPEG size and omit optional late reference images,
not the continuous video track or the only frame of a visual-only observation.
Return to normal after three fast reads. A failed transient publication can
retry the receipt once with the **same** request ID, never the operation.
A lost image becomes an explicit image error, not a usable pointer revision.
After a successful external read, allow 12 seconds for a plain observation
and 20 for a window image. A fresh plain read can replace a failed plain read;
after an image or action failure it is only supplemental evidence.

For external app observations, `read_state` can be `complete`, `dynamic`
(stable controls within a changing page), or `incremental` (time-sliced
traversal). In the latter two states only revalidated IDs are offered;
`settled` applies to those controls, not every pixel. A missing control
does not prove absence. A later observe resumes from paths, not cached
screen text. Do not request raw window taps on partial maps.

For global phone control, peers can also negotiate `skydive_visual_tap_v1`
with the pointer and an accepted video/context track. Only an observation
advertising `visual_click=true` permits a single `click` with target
`visual`, its current revision and the exact visible button text in `value`.
Android locates a unique label locally in the foreground window, checks
the surrounding controls and verifies the target pixels again after pointer
movement. Ambiguous, conflicting, stale or sensitive targets do not dispatch.
No OCR transcript is returned. Recovery may include a new observation, never
a replay of the gesture. Older peers continue using the existing targets.

`skydive_window_tap_v1` is separate from live media negotiation. It requires
global phone + pointer and support on both peers. A fresh eligible observation
or aligned `shared_once` image can grant one visual click without video.
On an unlabeled ordinary click, Android can also validate the text at the
requested point locally before any dispatch. Neither path uploads the local
OCR transcript or verification patches. `target_pixels` describes only the
local change, not task completion. A new `skydive_keepalive_v1` peer uses
numbered alive/ack messages and alternate transport recovery without extending
the Skydive control lease. No gesture is reissued by the heartbeat.

If the tree misses its hard deadline, Android can return a `visual_only`
observation with `read_state: controls_timeout`, empty targets and no
window image capability. This requires an already negotiated live frame
and matching foreground checks. Desktop marks it read-only or reports
`controls_timeout` if the sample is unavailable, stale or mismatched.
It is not an action lease. Never repeat a mutation to recover a lost read.

Resolve a target ID against the observation that issued it, not the index in
a later control list. An unrelated label change may be ignored for an
identified control if its owner, window, geometry, ancestry, row, state and
touch targets still agree. A window point on one identified button can survive
unrelated updates if the original local tiles, hit chain and list row match.
An image-only button must be under the nominated point, uniquely actionable,
visually distinct and rechecked against the original window and a fresh patch.
An accessibility description need not occur in printed text. For compact
described icons, match the foreground branch and the original local pixels
instead of using an adjoining OCR title. Check all hit risks before resolving
overlapping controls by ancestry, containment and sibling drawing order.
An OCR miss may resolve to a unique, exact Android button name from both reads,
but only when the visual attempt explicitly reported no dispatch. Editable targets can carry
`has_draft` and a system hint as their label, never the draft body. An
unchanged requested value returns `text_already_present_not_submitted`
without typing again. Neither this nor `text_entered_not_submitted` is a send.

After an explicit send request, click the latest GalaxySSI composer target
with `role: send` once. Android binds it locally to the conversation, editor
generation and attachments. A changed binding requires a new decision.
`submitted_verify_outcome` acknowledges local submission only, not delivery
or completion. Check the conversation before considering any further action.

An aligned window observation may advertise `surface_gestures: ["pinch", "swipe"]`.
Use `target: window` and its revision even on a canvas with no button.
Pinch values are `cx,cy,startRadius,endRadius` on the 0..1000 scale; radii
use the shorter side. Both fingers must fit and the touch corridors must still
match at dispatch. Check the resulting view, not just gesture completion.
If a normally complete scan stalls, the phone can resume the same focused
window once before dispatch. This retries the read only.

An Android pre-dispatch miss can include a fresh read under
`result.observation`. This does not change the outer `ok: false`, `error`
or `dispatched: false`. Accept the inline read only for a recoverable result,
with `ok: true`, `status: observed`, `settled: true`, a new revision, a
targets array and no nested observation or image. Optional `nearby_ids`
refer only to controls in this new read. They are hints for replanning, not
a default action. Fall back to a separate read for older peers or incomplete
observations; never refresh on denial, takeover or stop.

An accepted gesture is not proof of its effect. Desktop can refresh the
observation and retry that read once during a transition. Preserve the original
outcome alongside the new observation. `action_feedback` reports dispatch as
`not_dispatched`, `dispatched` or `unknown`. Only the model can select another
action with a new call ID. Never replay a mutation on timeout or treat
silence as approval.

For a sensitive tap Android leaves the native control visible and returns
`user_takeover_required`, `reason: native_control`, `dispatched: false`.
Pointer placement is not dispatch. No tap is queued, no review window covers
the foreground app, and the caller can finish there without a countdown.
Do not replay or try another path. Basic non-private device reads and opening
the system composer, dialer or connectivity panels need no extra review
after cross-app access and system permissions are checked. Explicit private
data consent, draft replacement and initial cross-app access still use local
notifications. On `confirmation_timeout` with `needs_user: true`, nothing was
dispatched; end recovery and wait for a new explicit instruction.

For an identified external button the phone can choose `method: node`
(the advertised Android accessibility action) instead of `method: gesture`.
The pointer still moves first. A named descendant may resolve an ancestor
hit by explicit ID or by a current aligned image point with a unique,
strictly enclosed native button. If an explicit named target's centre is
covered, a tap can be planned at a clear point inside that same control on
the same revision. Never move a user-supplied coordinate to a different point.
Touch injection must not follow an unverified node action. A rejected gesture
was not dispatched, while cancellation and callback timeout after dispatch
require outcome verification. A successful callback alone does not establish
the requested app effect. The stop button stays touchable and can move away
from a gesture path. Yield to the user on `stop_control_busy`.

On transport loss, Android detaches the old frame queue. The same call may
reattach to the existing projection for up to 30 seconds while reconnecting
to the same paired destination. Never reuse the consent token to create a
second display. Stopping sharing, locking the phone or ending the call ends
the projection.

### Private in-call messages

Desktop advertises `private_messages_v1` with result questions. A text-only
send creates an answer-only `rtvoice-answer-message-<uuid>` turn outside the
audio stream, not a voice delegation. Its `voice-display.txt` snapshot contains
the current dialogue, prior private questions and answers, and the new question.
Use the existing inline format for a small snapshot or a verified, turn-scoped
transfer otherwise. Reject incomplete context instead of falling back to an
executable task. Never attach the ordinary Agent draft.

When files are selected, Android submits one ordinary Agent turn with the
selected inputs, without the voice snapshot. Its UUID identifies the reply in
the original chat. The live reader uses `rtvoice-answer-message-<uuid>` as
a reference only, not another execution. The reply stays out of the spoken
transcript, overlays and minutes.

For attachment-only messages (0.20.146), `private_message` explicitly carries
`attachment_only: true` and `question: ""`. Otherwise require a nonblank
question. Do not synthesize a caption or treat the flag as a task grant.

An opted-in live chat can publish `private_message` with question, reply,
conversation and turn. The phone reoffers its recent messages on switching
from captions to live chat. Match the call, peer binding and conversation
digest. The voice model can request `galaxyssi_read_private_message` by
reverse index, never by arbitrary path or chat ID. Return the quoted
question/answer and available verified document and image evidence, without
executing it. At most 16 messages are addressable per call. Source references
are volatile (32 entries, one-hour lookup window); previously delivered
answers remain in the owning Agent chat. A meeting's transcription peer
never receives a speaking or tool grant.

Only Android phone meetings offer `meeting_keepalive_v1: true` in `start`.
If echoed in `answer`, the phone sends a positive, strictly increasing
`pulse_v1` integer in each `alive` and expects `alive_ack` with that number
from the paired Desktop. Only a new pulse renews the lease. An equal pulse
may be acknowledged again. Never use a broker ACK as a Desktop receipt.
The phone sends immediately and normally every 15 s. On local failure or
3 s without the negotiated receipt, send a fresh pulse, alternating verified
MQTT paths (`alternate_v1: true`, echoed on the receipt) and ordinary routing.
Do not persist pulses or replay commands. A legacy peer needs no receipt.

After SDP delivery a negotiated meeting can repair its control channel for
120 s beyond the normal 60 s lease. This is not evidence of media health.
Stop, revocation, and provider termination still take effect during repair.
No other voice mode or task authorization gains extra time.

| Start field | Purpose |
| --- | --- |
| display_text | Desktop `display` is acknowledged with `displayed` and the same display_id only after presentation. |
| agent_tasks | Deliver task proposals, not native tool invocations. |
| direct_codex_v1 | Negotiate one-shot Codex execution on both start and answer. No fallback to a phone planner. |
| caller_questions_v1 | With direct_codex_v1, control and progress receipts, return short clarifications to the original running Codex turn. |
| direct_revisions_v1 | With caller_questions_v1, let the caller correct an active direct turn. Never submit a replacement. |
| task_control_v1 | Request a status, replay, revision or stop via `task_control`. Match `task_control_receipt` by control_id. |
| agent_refs_v1 | With task_control_v1, keep an opaque reference when an Agent proposal is narrowed to a Desktop turn. A reference does not prove the execution site or grant any tool access. |
| prior_tasks_v1, phone_results_v1 | Optional read-only references to prior work or a phone receipt. Never resume an effect. |
| prior_stop_v1 | Separate opt-in with prior_tasks_v1 and direct_codex_v1. The phone resolves an explicit stop against the original conversation and paired computer. |
| result_questions_v1 | Reference a previous result by result_of. Only the phone's explicit selection may enter an answer-only turn. |
| usage_v1 | Allow foreground usage requests. Correlate `limits` snapshots by request_id. |
| progress_receipts_v1 | Use progress retries only when Desktop also advertises this flag in the answer. |
| progress_resume_v1 | Requires negotiated progress_receipts_v1. Extend status-only recovery across brief disconnects. |
| voice_history_v1 | Optional bounded context, never a command, attachment or permission. |
| project_chat_v1 | Optional opaque scope for the originating chat on an eligible pairing, not a project selection. |

## Spoken Codex allowance

Authenticated Desktop voice and paired executor voice (including Codex
composers) can expose the no-argument `galaxyssi_codex_limits` tool. It
reads `account/rateLimits/read` for the current profile off the signalling
loop. Only a formatted snapshot is returned to the requesting live thread
for speech. A stopped or replaced call cannot consume a pending result.
Never forward the raw RPC, credentials, credit balances or provider errors.
Meetings have no such tool.

The legacy phone `limits` request remains supported. When the voice tool
is present, `voice_usage` still refers to the current call's duration and
token statistics, not subscription quota. Neither lookup starts a task.

## Direct Codex execution

For ordinary computer work, the phone submits the caller's self-contained
instruction and only explicitly selected materials to the original paired
Codex contact. Require fresh post-AEC caller speech, live pairing and a full-executor grant.
An ordinary task proposal and its speech evidence may arrive in either order.
When native voice emits an input caption without an ASR completion marker, only
after the near-end utterance ends may it qualify one plain desktop proposal.
The first input still needs live speech or a local end within eight seconds.
After that match the same 45-second proposal deadline applies as for a final.
Fragments from that utterance update the evidence without renewing the deadline
or allowing another dispatch. An explicit in-progress caption also requires
a matching audio-buffer commit. A routing phrase naming the paired computer
is not itself third-party delivery; review the remaining scope and the proposed
goal, and never strip words from the goal delivered to Codex.
Never run caption text, treat a partial as final, or use that fallback for
approvals, withdrawals, corrections, attachments, schedules, phone or project actions.
Muting assistant output is not equivalent to muting the microphone.
Neither the session nor a tool result grants additional access.
The computer verifies the grant again before submission. Codex chooses its
tools; missing information or access is a question or limitation returned
as the original task's reply, not a trigger for a second run.

The phone assigns an `rtvoice-direct-` turn, a stable source message number
and a task UUID. Retry transport with the same identity. Deduplicate on the
computer and return the existing state. Never start a replacement turn after
an ambiguous submission or merge it into another active Codex task.
The command to stop carries the same route, contact, chat, turn, source
and task identifiers. If it arrives before dispatch, persist a terminal
`withdrawn_before_dispatch` record. Otherwise `stop_requested` is not a
terminal result: wait for an interrupted turn, a failure or the result
that completed concurrently. Stopping cannot undo prior external effects.
Bind a stop to the observed execution generation, including offline retries.
A pre-dispatch stop on the phone is a local fact, not a remote sequence.
The call and the Agent timeline address the same pending delivery. A stop
during phone registration is held for that chat and turn until publication
returns. It must not retire the incoming result or declare a running task
cancelled. A late send notification cannot replace a received stop.

Phone actions, explicitly bound project continuations, recurring schedules
and questions about selected excerpts remain separate scopes. Legacy
application review protocols below are not part of direct execution.

## Recovering a direct task

Transport can stop retrying its original envelope without establishing
whether the computer received it. On missing acknowledgement, keep the
pending result binding and report an unverified state. Neither phone
offline time, a silent Desktop nor a missing result body is permission to
time out the original execution, start another model, or send a stop.
Explicit payload rejection and authenticated terminal outcomes are separate.

Background recovery uses the original task identity and may fetch missing
result pages after rechecking the pairing and executor grant. The foreground
timeout only wakes that reader. Failed reads back off per task. Reconnection
can advance a stale read once, subject to the minimum probe interval.
This is independent of a user-requested progress lookup, which never asks
for the result body.

After Desktop restarts, an unstarted task requires its saved dispatch
checkpoint. An already dispatched Codex voice task can reconnect across
multiple restarts only by its original task, thread and turn identifiers.
Validate both the resumed thread and the subsequent read. A timed-out read
may repeat once inside the same RPC time budget. Missing or conflicting
identities do not authorize a new turn. An interrupted original turn is
cancelled, not a failure or a guarantee that no work was done.

## Stopping work from a previous call

The `previous_stop` and `previous_stop_choice` controls carry only their operation and a fresh control ID.
Neither accepts a proposed goal, task reference, turn ID or model-selected number. They never submit a new task.
The phone requires fresh caller speech. If the earlier task is not unique, it shows numbered candidates inline
and replies `prior_stop_select`. A separate spoken ordinal is valid once for 30 seconds against the displayed
snapshot. No automatic fallback to another row, even if the selected task ends while awaiting a response.
Before withdrawing, the phone probes the original paired task and checks the local receipt again. The durable
cancel is pinned to that execution generation. Only the original task's authenticated outcome can confirm
interruption; `stop_requested` means a request only. Neither control is automatically retried as another tool call.

## Read-only progress

Desktop sets `status_probe_v1` on `status` and `previous_status` controls.
For an outstanding direct task, the phone can query its original paired
computer using the existing recovery identity. No goal, result page,
attachment or transcript is requested. For earlier calls, resolve the
single matching task or let the user pick one before doing a lookup.
Recheck the pairing and original turn after the round trip. Never issue
a task or replay an effect to obtain its status.

Store only the normalized stage, execution generation and status sequence
in the original recall-eligible receipt. Ignore old generations, regressions
and duplicates. A generic cancellation may acquire its verified disposition.
Report `last_running` or `last_unverified` for stale live progress. Distinguish
`prior_running` (just confirmed) from `prior_executing` (historical).
Completion seen on Desktop is not proof of reply or file delivery on Android.

## In-turn clarification

During a negotiated call, the phone includes the direct turn ID in the
original submitted receipt and its retries. Associate it once with the
issued proposal. A receipt cannot change the binding or reopen a terminal
task. A task can arrive before this receipt; wait briefly for the match.

The executor tool `galaxyssi_ask_caller` may ask one factual question at a
time per call. It does not issue or approve a command. Desktop sends a
transient `task_question` with proposal_id, turn_id, task_id, a random
question_id and the question. Resend the same challenge on transport loss.
The phone validates the live call, grant and exact task before local speech.
Only a fresh final utterance after playout and listener arming is eligible.
No question or reply text belongs in status events. The reply goes to the
original Codex tool as data, not to a new task or a permission handler.
The same live channel handles a single non-secret native Codex
`item/tool/requestUserInput` question with no auto-resolution deadline.
Read option labels when present and return the caller's words under the
original field ID. Do not substitute a default, relay a secret field, or
use this mechanism for an approval request.

Match `task_answer` and `task_question_closed` by live session, pairing,
proposal and question. The first answer wins; a missing answer means no
clarification. Retire phone retries on matching close, withdrawal, expiry or
hangup. Recheck the active turn and grant before using the answer. An
explicit cancellation requests a stop, not rollback. Loss of the call only
ends the question: never replay the task or ask on a different call.
Report a real authorization blocker instead of asking for credentials.

## Correcting a running task

For an explicit revision to admitted direct work, Desktop sends a
single-use control_id with the original proposal_id and direct_turn_id.
Omit the model's proposed rewrite. The phone must have a new, unconsumed
final utterance on this call. If the final transcript trails the control,
wait briefly for that same utterance. Never attach files or history.

The transient task_revision carries those identifiers, the stable task_id,
the original turn_id and the caller's actual correction. It is not a new
task. Reject mismatched, expired, withdrawn and already consumed controls.
Recheck the route, paired executor grant and provider ownership. Use only
turn/steer with the active threadId and expectedTurnId. No start, resume,
automatic replacement or retry is permitted. Only the provider's matching
turnId yields revision_received. This means delivery, not application,
completion or rollback. On ambiguous delivery return revision_unknown.
The original task remains responsible for its own result.

## Proposals and progress

`task_proposal` binds a fresh proposal_id to a goal and target (phone,
desktop or agent). Keep independent tasks separate. Do not submit a second
proposal on an uncertain send. A native action still needs its own scope,
effect identity and permissions. The phone associates admitted work with
the original chat and turn; proposal_id is not a native idempotency key.
Include phone results when checking whether a reference may be omitted.
Never infer which reply a caller meant from one computer task alongside
another phone task. A generic Agent draft is not an editable Desktop draft.

`task_progress` contains proposal_id and status. `submitted` is local
admission, `waiting` a pending decision, `declined` no admission.
`routine_saved` acknowledges saving, not execution.
`replanned` and `revision_refused` concern the replacement, not success
of the original. `answered` means a reply exists, `stopped` reports a
terminal stop and `unconfirmed` means the outcome is unknown. A late verified
project answer may resolve uncertainty. Only a matching verified phone storage
receipt establishes file delivery. `local_readout` suppresses a duplicate
generic announcement; it does not assert playback finished.

For submitted, answered, stopped and unconfirmed, a negotiated sender may
attach progress_id. Reuse the same ID and payload on retry, after 900,
2000 and 4000 ms intervals, with an 8500 ms total age limit and up to
32 tracked notices. Match `task_progress_ack` by **both** progress_id and
proposal_id. This acknowledges queuing or deduplication only. A premature
answer can wait for retransmission after submission. Never retry the
underlying task, user approval, file transfer or control command this way.

If both peers also advertise progress_resume_v1, apply the same receipt
rules to declined and routine_saved. For these and the four
tracked statuses above, add intervals of 8000, 15000 and 15000 ms, with
a total age limit of 48000 ms within this live call only. This does not
recreate the schedule or grant a future read. Stop on acknowledgement or
hangup. Never retry waiting, edits, replay requests or stop instructions.

Desktop accepts progress only for a proposal it issued on this call.
Keep each proposal's terminal state for the call lifetime, independently
of the bounded recent-acknowledgement caches. A delayed submission or
waiting event cannot revive retired work. Only a tracked uncertain
project result can be resolved by a later matched answer or stop.

One-time mail consent is local to the call. `mail_status_v1` on a status
probe permits fixed mail-specific states. A stopped notice may include a
known `mail_issue`; only `mail_read_unverified` may qualify unconfirmed.
Do not include addresses, filters, questions, spoken decisions or results
in control receipts. Distinguish phone confirmation failure from provider
login failure. Never turn an absent receipt into permission.
The fixed issue code mail_readout_restricted means the conversation
does not allow a spoken review. No inbox request was sent. Do not ask
the caller to sign in again, emit the filters, or open a screen prompt.

For an isolated Desktop voice turn, Android can plan a single native
inbox step without a model round trip. The whole command must match a
supported period and either previews, previews with one literal sender
address or quoted keyword, or an explicit body summary. Each retains the
ordinary one-time spoken check, tool validation and scope-bound transport. The
original pinned reviewer can summarize the resulting evidence only.
A missing inbox capability (mail_tool_unavailable) is not a login failure.
Never strip filters or simplify multi-step, attached or historical requests
into this path. Pin the original structured argument digest locally in
inbox_scope_v1, excluding the separately pinned device. The default
previews mode and omitted detail are equivalent. Check before asking;
persist inbox_dispatched before publishing. Neither field is a wire grant.

An explicit one-time Gmail filter is an optional `gmail_label` of
`unread`, `starred` or `important`. Include it in the scope digest,
spoken review, signed native request and checked result, never in a
progress event. A missing, changed or unexpected label invalidates
the result, including a result with no rows. No automatic fallback to
an unfiltered query on an older peer. Do not combine this field with
the separate scheduled importance filter.

The first reviewer after a local read is a continuation. Refresh the
allowed tools from the observed step before attaching dependency data.
Only the scoped native receipt supplies the preview count, partial flag,
Gmail links and (for separately approved excerpts) body excerpt count.
Preserve every observed source ID in the review projection; shorten
individual fields before serialization and flag that as partial coverage.
If the set cannot fit, withhold it instead of slicing a serialized row.
The reviewer may cite an observed row by its local citation ID, never
by a URL from the email. A partial empty result is not an empty inbox.
With partial_reply_v1 on a status probe, an actual reply based on an
incomplete inbox observation can return partial_reply instead of reply.
The observation alone does not change task state. Preserve the result
for local replay and follow-up without retrying the inbox request.
An explicit separate timer clause has a distinct proposal and cannot
stand in for the one-time spoken approval.

## Named application reviews

Use the existing signed window review action channel, never a voice
control receipt, for titles, choices and pixels. Bind a named record task
to the final spoken app and scope, not a paraphrase or attachment.
Desktop derives tab eligibility from the live surface-list, perception,
activation and window-switch grants. Only on a window miss may Desktop offer an opaque
tab_search_v1 handle. An absent offer gives no authority to search tabs.
After a separate approval send locate_tabs with that handle in window
and an empty revision. Only matching native browser tab titles and
one-use handles can be returned. Require approval to activate and select
one via open_tab, also with an empty revision. These stages do not grant
page access, image sharing or file access. A rejected, expired or
uncertain operation must not trigger a new discovery or a blind retry.

For a literal WeChat or Taobao alias, require source_check_v1 in a matched
locate or locate_tabs response, and checked_source_v1 on every subsequent
image (wechat or taobao, matching the original spoken source). The first
field signals that Desktop enforces source checks, not that it has already
verified a site. The second means the process and, for a supported browser,
site and tab were checked around capture. Never downgrade to a generic
preview when the field is missing. No URL, process identity, page fingerprint
or recognition text is added to the response. The preview pixels themselves
may show the address bar. A different page before a gesture returns
window_preview_stale. Losing verification after input is uncertain.

For a checked WeChat image, optional capture_day_v1 is Desktop's ISO calendar
date at capture. Omit it if the day changes during capture. A phone does
not infer the computer's day from its own clock. The encrypted local
chat_days_v1 binding is the inclusive caller-date range, fixed at submission.
Only the phone can add chat_date_observed_v1 to a shared image result.
This boolean is local OCR evidence of at least one candidate line, not
proof of account coverage or a receipt for a file. It is never a tool input.

Do not treat selecting a tab or receiving a screenshot as reviewing
the requested record. A screen-only answer requires the same source,
one shared initial preview and a matching changed, shared frame for
each subsequent scroll. It cannot certify account-wide coverage, file
delivery, or a business action. Keep screen text out of the tool scope.

## Pinned work

Only Desktop can attach `project_ticket_v1` or `project_documents_v1` to
an eligible proposal outside model output. A continuation ticket is
single-use. Document lookup has its own opt-in and binding. Neither can
select a different computer, chat, directory or thread. Queue before
submission if busy; reconcile a lost acknowledgement read-only. Never
fork, start a replacement conversation or repeat an ambiguous turn.

For a linked turn, the existing `project_waiting` pulse can carry
`project_wait_v1` (ahead, active or occupied) and a strictly increasing
wait_revision on a reason change. Ignore stale revisions and waiting
pulses after execution starts. A probe with project_status_v1 receives
project_queued, project_active or project_occupied; older probes see
received. None of these signals is execution.

Each project progress message also carries a positive project_pulse_v1
sequence, including heartbeats with an unchanged wait_revision. Only new
progress for the matched route, invocation and request digest renews the
live wait. Ignore reordered stages, repeated sequences and unnumbered
pulses after a numbered one. Legacy timestamps are compared only within
the same invocation, never against phone wall time. The final receipt
does not require a pulse and remains eligible for read-only recovery.

After reading the exact new completed turn, verification.evidence can
include project_work_v1. Count completed file-change items (not files),
commands with explicit zero exit, failed steps and unverified steps.
Do not count shell actions by the desktop user or terminal polling.
Do not send step contents. An empty observation is distinct from an
unavailable or ambiguous record. Neither a reply nor a zero exit code
proves tests passed. A cold receipt uses the original observation only
after read-only reply reconciliation.

When a negotiated receipt lookup survives a lost project observation,
the non-retryable project_receipt_pending error releases the live waiter
without consuming its lookup ticket. It is neither a terminal failure of
the original turn nor a progress pulse. Do not resend the operation.
An interrupted submission can yield a replay with project_reconciled_v1
in verification.evidence. This is a later observation of the original
final answer. Receipt time includes the gap, not just Codex runtime.
For an exact turn observed as failed or interrupted, the replay is a
non-retryable failure (project_record_failed or project_record_interrupted).
Require the same invocation, binding and matched turn evidence. Only the
opaque proposal is returned in output, never the partial answer, provider
error or tool logs. Verification applies to the observation, not execution
success. It does not prove a rollback or a user-requested cancellation.
The phone can queue its own fixed project failure explanation and set
local_readout on the stopped notice. As with a locally read answer, omit
the redundant generic voice notice only for this proposal. A later stale
unconfirmed notice cannot downgrade an observed stop.

Scheduled public research requires `voice_public_schedule_v1` on the
same connector. Each occurrence uses a new isolated scope, not the
interactive session, linked project, or private mailbox grant.
Keep a recognized schedule prefix from the final speech event even when
the suggestion omits it. Review the original schedule or decline it,
never perform an immediate run as a fallback. Reject private lookups
before rendering a public scheduling prompt. Scheduled inbox digests
are a separate capability and cannot borrow a one-time read.
See [implementation boundaries](../architecture/realtime-voice-handoff.md)
for receipt validation, local consent and supported platform paths.
