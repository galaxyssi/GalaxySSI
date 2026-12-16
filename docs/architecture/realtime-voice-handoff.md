# Realtime voice handoff

**Current computer route:** [direct Codex execution](../protocol/Realtime-Voice-Handoff.md#direct-codex-execution).
This replaces the phone-planned one-off computer workflows below, including
inbox, document and window routing. Those sections describe legacy native
tools, not steps to apply before or after a Codex delegation.
See [direct task recovery](../protocol/Realtime-Voice-Handoff.md#recovering-a-direct-task)
for the distinction between delivery retries, status reads, stopping a task
and reconnecting to the original Codex execution.

## Current boundaries

- Chat captures into a local Web Audio graph. The AEC3 reference is the same
  post-gain signal sent to the speaker. Only the processed destination is sent
  to the chat peer. Do not replace it with a raw track on recovery. Meeting
  transcription has a separate input path and no assistant playout.
  For barge-in, briefly lower remote playout on local post-AEC near-end
  activity. Corroborating upstream speech gates only the assistant branch
  until a reply boundary or the bounded release after near-end speech.
  The microphone, encoder, post-gain reference and the user's transcript
  remain live. This is not evidence of echo rejection on a physical route.
- `RealtimeVoiceService` tracks the connected conversation, not the visible
  page. The voice peer is not the owner of submitted Agent work.
  An ended input track in chat triggers a replacement on that peer, upstream
  of AEC. Back off to 15 seconds while the device is absent, waking on a
  device change. Do not reacquire during manual mute, on OS track suppression,
  or following a permission denial. Report temporary loss separately from
  user mute and require fresh speech evidence after recovery.
- Desktop `VoiceAgentHandoff` serializes admission, not execution. A successful
  tool receipt distinguishes a proposal queued in this call from one sent to
  the phone; neither implies approval. Only the matching submission or decline
  releases the pending request before expiry. Each queued request can wait up
  to 90 seconds for a slot. Never replay an uncertain send. Stop or revocation
  drops unsent proposals, while already submitted work belongs to the Agent.
  A spoken status check can make one more read-only probe after four seconds
  with a fresh control ID and the same proposal. Either receipt ends the lookup;
  the original eight-second deadline does not move. There is no automatic
  reissue of the task, stop, revision or playback. Keep withdrawn and expired
  unsent drafts distinct from a published request whose receipt was lost.
  A publish exception leaves delivery uncertain. Keep the original token
  and a digest for late admission, not a second copy of the instruction.
  Do not end the voice call or block unrelated proposals on this uncertainty.
- Keep independent requests separate, even in one utterance. Preserve conditions
  and dependent steps together. Android `VoiceTaskHandoff` owns review, attachment
  selection and submission for each proposal independently. Dialogue history
  is context, never an instruction or a source of implied consent.
- An ordinary, standalone delegation in focused realtime chat skips the initial
  confirmation when there is recent input speech evidence. The local WebRTC
  page correlates post-AEC near-end activity with an input caption. This is
  not speaker identification, proof of intent, or an operation grant. It
  neither edits transcription nor suppresses barge-in. Muting or detaching
  clears eligibility. No draft or transcript is attached on this path.
  The phone still owns selection of sources and attachments, sensitive action
  review, schedules, pairing checks and downstream tool permissions. Duplicate
  proposals for the same goal within one input are not submitted again.
  Once the whole final utterance has parsed as a timer, one-time alarm,
  reminder or supported dated inbox request, it cannot automatically admit
  an unrelated generic proposal. An explicitly separate inbox request and
  countdown may share the utterance. Check each against its own original
  parameters and consume each at most once, in either order. A condition
  such as "if there is mail" is not an independent request.
- A phone-only countdown with no materials may use `VoiceTimerIntent`
  directly. Bind controls to one saved operation ID in the current conversation,
  including across unrelated plans. Duration-qualified controls refer to the
  original duration, never the remaining seconds. Recheck the selection under
  the execution lock. A stale ID, ambiguous selection or missing match does not
  authorize a fallback. A clock launch is not verification: only matching
  labeled observations with decreasing seconds establish a running countdown.
  An uncertain result must not trigger model-driven retries.
- The direct next-alarm and one-time reminder paths require phone targeting,
  no attachments and the original stored command. For automatic admission
  match the fresh final utterance to the structured operation, including
  time and reminder text. Equivalent formulations share one admission per
  utterance. Recheck scope before the durable effect. A Clock intent is a
  handoff, not proof of an enabled alarm. Never encode an arbitrary date as
  a next-occurrence alarm. Local reminders use unique delayed work, not a
  periodic model task or an exact wake-up guarantee. Verify the stored job
  and check the original entry and digest again at delivery; no reminder
  text in work input, no recovery of deleted chats and no third-party sends.
- A phone may request a compact `native_tools_v1` index with connector presence.
  Desktop sends it only to that paired route, before relay configuration and
  full discovery. The index lists available IDs, never keys, schemas or grants.
  Android checks the sender, fingerprint, pairing route, local scope and
  versions. A missing index can be filled by the regular manifest; a stale
  entry from an earlier pairing cannot participate in planning. Voice planning
  waits at most four seconds on a cold cache. Actual invocation rechecks access.
- `VoiceTaskProgress` joins non-streaming replies and files by conversation
  and turn. A reply is not proof of a verified effect. Desktop's speech
  notifications report state, not arbitrary result text. A local_readout
  flag on an answered receipt suppresses the matching generic notification;
  it is neither an execution receipt nor a playback completion receipt.
- `galaxyssi_ask_result` is a call-scoped follow-up, not a repeat execution.
  Never guess a missing reference across multiple proposals. Android accepts
  only an admitted Desktop reply body, not a storage receipt, stream, draft
  or other conversation. Up to 512 nonempty lines may be reviewed; filtering
  is local, selection starts empty, editing clears it. Only explicit lines
  (32 KiB UTF-8 total) travel with the question as one verified inline input.
  The new `rtvoice-answer-` turn requires advertised support and uses an
  ephemeral text-only planner with no host tools, research or thread reuse.
  Never downgrade it to ordinary attachment upload, agent handoff or execution.
- When the phone negotiates prior_tasks_v1 and task_control_v1, previous_status
  and previous_replay are read-only operations. They accept no task reference,
  goal or materials. Android considers up to 32 recent non-question voice
  turns in this chat and excludes this call, retired plans and other pairings.
  Require a matching computer, route and peer digest plus recall eligibility
  at submission and lookup. Private, tracking-paused and legacy unmarked turns
  cannot opt in retroactively. Historical observations are not live progress.
  Multiple matches require a phone selection; replay always requires one.
  Recheck after selection and between speech segments. List stored previews;
  inspect a selected task's files locally. Only an explicit replay may read
  the answer aloud. A negotiated [status probe](../protocol/Realtime-Voice-Handoff.md#read-only-progress)
  may refresh the selected task's metadata without asking for result pages.
  Record observed Agent phases after transcript ownership checks, including
  post-hangup projections. A failure or cancellation can include an answer;
  keep that state visible separately from reply and verified file availability.
  Return a fixed status code, never a prior turn ID, title, result or file.
  This path does not resume, cancel or redispatch work.
- `VoiceResultSpeech` queues eligible replies while the originating chat is
  visible and unlocked. It selects an installed offline voice, passes each
  synthesized WAV once to that call's WebView and uses the same gain and
  post-gain echo reference as remote audio. Local VAD, remote playout and
  server speech events gate playback. Interruption discards the rest of the
  current reading; replay is explicit. A missing language voice, synthesis
  timeout, missing WebView fetch or decoding failure skips that result, not later independent
  tasks. Loss of the engine, focus loss, mute or hangup clears
  playback, not the submitted tasks. No task body is attached to a speech
  receipt. In particular, local readout alone does not put a private result
  into the realtime model context.
- `AgentTimerExecutor` checks a labelled timer against two observations.
  Each conversation retains up to four timer bindings. Slot zero preserves
  the original checkpoint format. Auxiliary slots have independent ledger
  keys, label indexes, owning turns and expiry claims. Only verified running
  or paused voice timers with distinct durations can coexist with a new timer.
  Do not reuse a live or uncertain slot. Multiple visible timers require an
  isolated accessibility subtree per label with its own clock and toggle.
  Only operate on that row. Verify cancellation against the previous visible
  set in the same window before starting a replacement.
  An inaccessible or ambiguous Clock display is not permission to retry.
  A verified voice timer can be observed for a matching firing screen or
  an alarm notification from Samsung Clock when already authorized. Require
  the exact timer label, elapsed lower bound and current operation identity.
  The firing channel is shared with alarms. Time alone, a disappeared timer,
  or a channel name cannot prove expiry. On an actual firing event, resolve
  the unique hashed label in the checkpoint index. Re-read the latest timer
  and require the same boot and monotonic lower bound after a process restart.
  With no boot marker only the original in-process watcher is eligible. A
  reboot, ambiguous label or stale checkpoint is not evidence of expiry.
  Supersede an older automatic reading for exactly that operation on a
  newer verified observation, removal or firing. Do not discard the
  historical receipt, explicit replay, another timer or a private question.
  A rejoined call can announce a newly observed firing only if the original
  phone request allowed it, the same conversation is eligible and the
  pairing, route and peer digest match. The event must postdate connection.
  This local reminder has no new proposal, model input or progress ACK.
- `DesktopControlManager` has scoped pairing, window operations and receipts.
  A paired desktop is not proof of access to a mailbox, shopping account,
  message history or a particular project. Check capabilities at dispatch.

## Reviewed computer execution

The paired Codex planner produces an ActionPlan. `execution_location=phone`
identifies the owner of dispatch and validation, not the device doing all
the work. For a reviewed Desktop-only voice turn the phone supplies a
narrowed registry of paired proxies, not the general phone tool inventory.
The planner must not silently substitute its own shell, account or project.
Regular phone plans and unbound requests do not inherit this route.

1. Resolve the pinned pairing from the turn receipt. Check both the route
   and the advertised version and availability of the requested proxy.
   Foreground window review uses its own interactive authorization.
   The phone can correct a proposed Desktop goal before submission. Editing
   changes neither destination nor disclosure requirements and clears checked
   attachments and screen excerpts. An admitted task is not silently replaced.
2. Scope the Desktop invocation to the authenticated client, conversation
   and task. Suppress simultaneous retransmissions before allocating a
   worker. On a completed effect, use the same idempotency key on retries;
   a legacy receipt without ownership cannot safely be replayed. Cancellation
   can precede the request. Under cache pressure, discard bulky results
   before discarding Link claims. Retain compact markers for cancelled and
   evicted Link actions through the seven-day packet lifetime. A marker
   blocks admission but cannot recover output or prove success. Flush the
   claim before starting a handler. This is not an unlimited exactly-once
   guarantee.
   A voice tool call carries a latest start time in epoch milliseconds
   based on the phone's remaining invocation budget. Desktop rechecks
   pairing, cancellation and expiry at admission, after receipt replay.
   This gate assumes synchronized clocks and never terminates work already
   admitted. Older Desktops may ignore this field.
3. Only the matching call, invocation, task, conversation and computer can
   resolve the pending phone request. Cancellation intent is not confirmation
   that a process stopped. A timeout without a receipt is an unknown outcome.
   Pin the route for dispatch and cancellation. Recheck the original peer
   binding and Desktop Executor scope under the publication lock for progress,
   results and file chunks. For opted-in slow calls a best-effort progress
   event after 600 ms reports receipt or handler start, never verification
   or delivery. If admission took longer, handler start may follow separately.
   Phone queue acceptance is not MQTT acknowledgement; broker acknowledgement
   is not Desktop receipt. A fast result can skip any of these observations.
   A duplicate-in-progress response never settles the original waiter.
   Check nested receipt identity, status, tool version, claim and input.
   Desktop echoes a digest of the original arguments before namespacing
   workspace IDs. A replay refers to the original invocation, not a new run.
   When the original executor advertises receipt_lookup_v1, a voice tool
   waiting at least six seconds in total can spend the last third of its
   budget (at most six seconds) on one transient desktop_tool_receipt_request.
   This query carries call/task/chat identities and the original binding hash,
   never a goal, arguments, confirmation, idempotency key or attachment.
   Check the pairing identity, task scope, call and original binding together.
   Look up only completed successes less than three minutes old and verify
   input and output hashes. A missing, expired or cancelled entry does not
   settle the waiter. The first valid reply wins within the original deadline.
   A lookup never calls a handler or sends file chunks. Mail results are not
   recoverable via this path. Reviewed search, comparison, file return and
   screen results stay in memory only; persist their claims without content.
   Unkeyed ordinary observations can also be recovered only in memory.
   For a recalled voice task on its original computer, commit a short-lived
   encrypted locator with the dispatch observation before publishing. A new
   Android process can issue at most two additional read-only probes within
   three minutes of dispatch. Reserve each attempt before publishing. Recheck
   the original user turn, conversation privacy, paired executor, route, tool
   and request binding. Never probe mail, mail-to-file or window operations.
   Deletion clears the conversation's locators. Cancellation, retirement or a
   terminal receipt prevents further probes. A late response only reconciles
   that step in the original chat. An interrupted native voice action without
   a recorded outcome must not be replanned as a fresh operation by startup
   recovery or the watchdog. A saved, verified result can still be observed.
   The turn details keep phone observation times for the last 64 tool calls.
   Elapsed time is measured on the phone's monotonic clock from dispatch to
   a matching result, including transport and Desktop work, not one-way
   network time. Do not infer elapsed time for late receipts after restart.
   The journal retains fingerprints, not paths, arguments or result text.
   For 24 hours a late result with a matching request fingerprint and live
   pairing can clarify a step, not resume work or mark the whole task done.
   The stop control on a live Desktop task addresses that turn only. Leaving
   the call does not set its cancellation flag. A cancel ACK reports receipt
   only, even when Desktop sent a kill signal. A correlated execution result
   distinguishes cancellation before admission, interruption with possible
   effects, and a completed step that stopping could not undo. Late receipts
   can update one process entry for the original conversation for 24 hours;
   they cannot run another step, reissue a task, or replay its contents.
   With task_control_v1 enabled by the phone, the backing voice thread can
   request status, a suggested draft correction, stop review or local replay
   via galaxyssi_desktop_task. A correction cannot change the target or add
   materials. It must match the visible, unsubmitted draft. Accepting it
   clears selected materials and returns to review without submitting.
   A pending queue slot can be withdrawn before it is sent to the phone.
   Process buffered voice controls before releasing the next slot. A local
   withdrawal does not need a free network request slot.
   A queued ordinary draft can be revised without changing the deadline,
   requested materials, device, position or reference. The new text still
   requires phone review. Never revise a scheduled job through this path.
   After submission the phone may offer to replace a still-active Desktop
   plan without attachments or prior text. Require a separate, time-limited
   confirmation showing both goals. Serialize retirement with native and
   signed window dispatch on the encrypted receipt writer. Writes, transfers,
   terminal commands, possible window switches, scrolling and unknown actions
   seal the old plan against replacement before publishing. No timeout or
   failed delivery reopens it. Read-only lookups already admitted may finish.
   On retirement, block further dispatch, cancel only the old turn and
   submit a fresh plan under the same proposal reference, in the same chat
   on the same computer. Never carry over approvals, selected evidence or
   pending result speech. If resubmission is unconfirmed, do not retry or
   revive the old plan. A replacement review is not a submission receipt.
   Its opaque references are per call, not workspace IDs. Only one computer
   proposal allows an implicit reference. An ambiguous request never selects
   the newest turn. Pending phone receipts are correlated independently and
   expire after eight seconds, including the optional read-only status
   probe described above. Only fixed status descriptions
   go to the model. Android checks the active conversation, pairing, unlock
   and focus. Stop needs a time-limited confirmation for the exact live turn;
   local replay uses the existing offline reader, not the voice model. A
   playback queue entry is not evidence that a result was spoken.
   A status ending in _stored additionally attests to at least one verified
   return in private phone storage for that turn. Only the local storage
   verifier can add this evidence; neither an attachment card nor a model
   answer suffices. It does not imply a completed task or public download.
   Agent lifecycle, desktop execution and team acceptance are distinct.
   A phone agent finishing its turn is not evidence of remote success. A
   team must match the conversation, run and original task, succeed and
   explicitly accept the goal before a status query can report acceptance.
4. File discovery is metadata-only. A scoped query can find candidates in
   approved roots. Before automatic dispatch, compare a fresh final speech
   event with the proposal's transfer, ranking and draft restrictions. A
   changed delivery scope, lost exclusion or invented ranking is a reason
   to ask, not to proceed. This does not match or edit transcripts to detect
   echo. The saved goal still constrains comparison and return after planning.
   Asking for a final requires a content comparison, even with one result;
   a final marker is not evidence of approval. Search locations include
   Desktop, Documents or Downloads; disclose incomplete scans. Apply extension,
   relative-path exclusions and inclusive Desktop-local modification dates
   before limiting matches. A message date is not a file timestamp. A relative
   path and its selection ID are kept together in bounded search history.
   Count omitted rows separately from unreadable entries. A relative
   candidate path is not a workspace file handle. It does not authorize a
   content read, prove the latest revision or establish delivery. Workspace
   files need a matching read or digest; a transfer needs a recipient receipt.
   For version checks, review up to four search candidates and literal
   inclusion/exclusion phrases together. Desktop consumes the IDs, compares
   extractable text locally (PDF, DOCX, XLSX, PPTX, UTF-8 TXT/MD/CSV) and
   returns status and first-hit positions, not document text. Include Word
   header and footer definitions, nested tables, and PowerPoint groups and
   tables. These are stored text checks, not a rendered-page inspection;
   even an unused header definition may contain an exclusion. An empty page,
   hidden worksheet, time/size limit or parser failure prevents a positive
   match for that file. A text match does not verify a signature or final
   version. Image-only content is not read; there is no OCR.
   Only matching snapshots get replacement IDs, with the original expiry
   and a pinned byte digest. Android checks row order, hit ranges and
   completeness. A new review supersedes earlier checks for this turn,
   even if declined. Recheck the selection after the transfer prompt.
   The planner only receives a replacement ID for a complete comparison
   with a unique choice. Default: exactly one text match. For an explicit
   request only, the comparison review can instead apply highest_version
   or latest_modified to the text matches. The former requires a common
   folder, name prefix, marker (v, rev or 版本) and extension, with one to
   four numeric components before the extension. Compare components as
   integers, padding with trailing zeros. The latter uses snapshot times
   in milliseconds rechecked against the initial search before return.
   Neither rule establishes approval or finality. An incomplete check
   or disagreement between devices cannot produce a transferable result.
   With explicit phone delivery and offer_pick=true, Android requests
   pick_on_tie in the reviewed confirmation (not the tool arguments).
   Desktop holds equally ranked matches in one expiring group. Android
   derives the shortlist independently and asks the user to choose only
   among the leaders. Never use this to compare unrelated version families.
   Only the phone keeps the group token; it is omitted from planner results.
   When the only pending action is the unsent reviewer of the current
   comparison, the phone can propose the exact receive step locally through
   the normal plan parser and safety policy, without a model round trip.
   Picking is not approval to send. The separate foreground return approval
   binds the exact choice and group. Redeeming one consumes all siblings,
   even if a subsequent file check fails. Older peers, cancellation or no
   active review leave ties unresolved, with no automatic fallback.
   Desktop discards losing handles; Android checks the selected index
   independently and exposes only the winning replacement to the planner.
   Otherwise report the evidence without transfer authority
   and ask for a distinguishing detail. A voice plan cannot run more tools
   after a declined review, unshared scroll, ambiguous comparison or
   unverified return. It may still report the outcome in the original turn.
   Direct voice searches also run alone. With one complete candidate the
   user can review that exact file. With two to four, both the phone and
   Desktop require a single comparison of the full set. A direct filename
   need not occur in the body; a mail reference still must. Larger or
   incomplete searches have no transferable handles. Step receipts keep
   counts, coverage and the selection decision only, not filenames, phrases
   or source text. Distinguish an incomplete check, no match in the scoped
   search, and a non-unique result even when an explanatory reply exists.
5. A returned document is a separate action. Eligible search results include
   an opaque candidate ID valid for ten minutes in that Desktop process
   (up to 512 recent candidates). Return only one selected regular document
   or image, up to 16 MiB, to the phone that requested the search. There
   is no third-party recipient parameter. The phone must show a foreground
   one-use review of the computer, folder, relative path and size. General
   full-access consent does not satisfy this review.
6. Desktop consumes the candidate before opening it. Check the original
   root, task scope, file identity and size, then snapshot the bytes from
   the checked handle. A new selection is required after replacement,
   expiry or restart. Neither the absolute source path nor the byte stream
   belongs in the planner response. Send encrypted artifact chunks via the
   durable outbox with the original recipient binding; never register a user
   source directory for task workspace cleanup.
7. A queued return is not proof of delivery. Android checks the task,
   candidate, name, size, artifact identity and decrypted SHA-256 in app
   storage before presenting the receipt and file card. A failed or partial
   transfer is not an instruction to repeat the read. Keep the encrypted
   review association for at most 24 hours of late delivery. A verified
   late file may be attached to its original existing turn, but it cannot
   reopen the task, mark the whole goal complete or suppress the final
   answer. Saving to public Downloads is a separate user action.
   Pin the reviewed pairing fingerprint and first artifact identity before
   ingesting chunks. Recover on Agent startup as well as broker reconnect.
   Voice returns post under one selection key without waiting for a planner
   response. Read back the local card and original source identity before
   publishing a storage event. Retain the scoped digest for duplicate ACKs,
   not the card. A local receipt readout uses a separate key and fixed text,
   never a filename or the task's final-answer slot.

Restricted pairings may still chat or send explicit attachments. Check
Desktop Executor access both before presenting a native Desktop proposal
and before submitting it. Neither speech nor a model can grant that access.

### Connected inbox read

Compare the connected mailbox address and provider ID (when present) before
and after search, even for empty, scheduled or previews-only results. Abort
on a mismatch before reading bodies or resolving document candidates. Check
again after any excerpt reads. A one-time request for important messages
asks the planner to prioritize reviewed evidence, not search for that word.
Only explicit wording such as "marked important", "unread" or "starred"
selects a Gmail flag for a one-time query. The schedule's importance filter
remains separate. Restore omitted constraints from the final utterance,
never conflicting values from a proposal. Ask about the selected flag in
the private question. Apply it before the search limit, check the label of
every search hit and mark skipped hits as partial. If a message loses the
label during a separate excerpt read, withhold the result. Match the
returned scope again on the phone before preparing or citing the answer.

The phone proxy accepts today, yesterday, the last seven local days, or
the previous Monday-Sunday week. Expand these to local midnight boundaries
before signing the reviewed arguments. Optional mailbox, sender and literal
keywords are part of that one-use foreground review. The ordinary phone
planner does not acquire arbitrary MCP access.

For a plain one-time voice inbox request with a recognized date range,
expose only the pinned inbox preview step and reject invented sender,
account, keyword, body or date changes. An unadmitted mail request without
selected materials cannot fall back to an editable prompt showing filters.
Ask for a new request rather than showing a private correction on screen.

For a dated preview filtered by a literal sender address or a quoted
keyword, retain the original spoken constraint even if the proposal
omits it. A dated body summary requires its own excerpt scope. Never
infer an email address from a name, or use the preview grant for a
body read. Keep only the scope digest in the local route binding and
check the actual arguments again at dispatch and summary time. Mark
the bound read consumed before publish, even if its receipt is lost.
One independently stated countdown clause does not enter the query
or change which spoken approval is required.

In the originating live chat, the one-time mail review is voice-only. The
phone speaks the mailbox, applicable filters, file constraints, period and
level of access using offline audio. No review fields or response options
are put into the transcript, a task card or a dialog. Only after local playback completes can fresh near-end speech
and a matching final input transcript answer that question. Audio commit,
speech-end and interim captions alone cannot grant access, even if the
user pauses long enough for the local settlement timer. The phone accepts a
scope-specific phrase, not an unqualified yes or a model tool call. This
is not speaker identification. Loss of focus, interruption, an unclear
answer, a changed pairing or timeout cannot grant access. No fallback
popup or automatic replan on refusal. Text tasks keep the ordinary review;
this never authorizes a schedule, file transfer or external send.

Before playback only, allow up to twelve seconds total for the shared review
slot, focus and audio availability, reserving time for an answer.
If a phone clock operation has been admitted, use the same bounded wait
for that operation's receipt before starting the private question. This
applies regardless of which proposal arrived first. The actual countdown
does not hold the review slot until expiry.
The page must consume the one-use audio buffer within four seconds.
This does not limit the quiet wait once the page owns the audio.
If a remote assistant acknowledgement arrives over a local readout,
yield and resume the same decoded segment after quiet, including up to
120 ms of overlap. The old source cannot acknowledge playback. Local
or server-detected user speech still interrupts, including while waiting
to resume. Yielding neither extends the review deadline nor opens the
answer listener. Distinguish the first yield, resume and interruption in
the local review timings, without any audio or transcript.
Require acknowledgement of the call-specific answer listener; stale
cleanup from another task cannot interrupt playback or disarm that listener.
The underlying Agent tab is not evidence of ownership. Check the active
call, its admitted turn, the focused voice dialog and the exact peer.
An interrupted question is not replayed. A local review failure is distinct
from a provider denial: no Gmail request has been dispatched at this point.
Diagnostics use a fixed decision code and first elapsed millisecond offsets
from local review entry for scope, slot, call, speech queue, synthesis, audio
readiness, completed playout, acknowledged listening, final answer and
destination recheck. Do not log the account, filters, prompt, answer or
request identity. Only the WebView listener acknowledgement within four
seconds of playout opens the answer window. The waiting worker checks this
deadline independently of the UI thread. A conversation that
disallows readout returns its own reason
before queuing speech. Do not report this as a login failure or suggest
that the user declined the request. For verification exercise a brief loss of focus before playback,
an interruption during speech, a changed call and a scope-mismatched reply.

Desktop uses the running Codex App Server, a temporary read-only connector
thread and no model turn. It does not bind, resume or fork a project. Check
the advertised service, account and supported read methods. Refuse missing
or ambiguous connections, requests for additional authority, cancelled reads
and changes of pairing. By default return at most ten scoped Gmail previews
with source links, not bodies, attachments or recipient lists. A further page or rejected
row implies incomplete coverage. Treat previews as untrusted data; after an
inbox step the supervised plan may only give an answer or explain a blocker.
The replay ledger keeps the claim, not the preview text. The encrypted
delivery queue and the initiating conversation still carry the result.
Use a structured review projection even for the first dependency.
Keep source IDs for every validated message before reducing individual
preview lengths. Mark that reduction as partial in the result heading.
Check the count, unique source links and any excerpt count against the
original native receipt, not the output of the reviewer. A missing receipt
cannot support even a zero-message answer.
This adapter requires a compatible signed-in Gmail connection. A tool
manifest or a protocol schema alone does not prove account availability.

For explicit body summaries or action-item requests only, an interactive
query may ask for detail=excerpts. The distinct one-use grant binds
the date window and filters. Read the first three validated message IDs
in the same temporary connector thread. Only the main inline plain text,
up to 1,200 characters each, may be added to the previews. Never fetch
attachments separately. Recheck the message IDs, inbox membership,
date scope and mailbox. Unsupported bodies and clipping mean partial
coverage. Android rechecks the result shape, limits, times and sources
before exposing any excerpts to the planner. Scheduled queries and
document searches have no such grant. Readouts keep link labels but not
URLs; the original links remain in the transcript.

### Scheduled public research and phone clock actions

For a recurring voice proposal with an explicit leading time, Android parses
the schedule once, reviews its clock and work together, then saves those same
fields locally. No planner round trip edits the user's reviewed action. It
does not run at save time. Ordinary delegated tools cannot create a schedule.
The originating chat, phone/agent route and computer identity are frozen.
The editor can update or pause the work but cannot change its executor.
Generic voice schedules do not carry selected files, private inbox grants,
previous results, conversation history or device screen context.

Only a deterministic phone clock action can use the local route. A public
lookup needs the same paired Codex contact with voice_public_schedule_v1.
Recheck the route, pairing, chat and scheduled revision on dispatch. A
missing team record after dispatch leaves an unverified receipt, not another
submission. Each occurrence has an independent scope. Desktop allows native
live search in an isolated read-only thread without account connectors,
shell, member recall or local tools. The phone compares cited URLs with
authenticated search receipts for this occurrence. No evidence or a mismatch
means unverified. A receipt attests to a returned URL, not factual accuracy.
Inbox schedules use the separate policy below.
While the original call is still active, a newly committed occurrence can
enter the normal speech queue after insertion into the original transcript.
Match the saved revision in the live call, not just the chat. The reply does
not revive the save proposal or another call. An older queued result can
yield to a newer one while the app lacks focus.

### Previously scheduled Gmail headers

Realtime calls no longer register a separate inbox scheduling tool. This
section describes existing schedules only. The phone owns
the mailbox field, local time zone, conversation, route and paired computer
fingerprint. A focused, unlocked review is required to save, edit or resume.
Saving does not run a query. The schedule is not a reusable mail grant:
the generic model tool registry has no digest execution entry.

After a missed alarm only the most recent cron occurrence is eligible for
up to an hour. Calendar days use the reviewed time zone; a rolling 24 hours
uses elapsed time. A persisted claim precedes a transient dispatch using
the occurrence ID. A crash after that claim leaves the result unverified;
there is no automatic repeat. Desktop checks the occurrence, pairing,
account and scoped query. The phone checks the receipt and returns at most
ten dated Gmail links in the source conversation, not a mailbox preview
in system notifications. Incomplete search coverage stays unverified.
This is a header digest, not a body summary or a general background agent.

### From Gmail to a document

An explicit request to locate a document mentioned in Gmail can instead
start with mail.documents. The separate foreground review covers one phone
date window, sender or topic, root, format and exclusions. An inbox-summary
approval does not authorize file search. Desktop extracts a single literal
file stem or document number from the returned subjects and snippets; no
email body, preview, link target, attachment or sender instruction becomes a
command. Only the clue, source link and file search metadata go to the planner.
The dates constrain messages, not file modification times.

Partial mail coverage or conflicting references stop lookup. Search yields
at most four candidates. All must be eligible and compared together against
the clue before any can be returned. Search handles cannot authorize a direct
transfer. Incomplete or unresolved comparisons issue no planner handles.
Only the exact verified selection can proceed to the existing file return
review for the initiating phone. The search covers at most six subfolder
levels. Eligible subfolders left beyond that depth mark coverage incomplete.

### Locate an open application

For a named app without a search connector, a reviewed Desktop voice plan
can supply a literal fragment of the approved goal as `window_title`.
Discovery requires both the window review grant and the surface list grant.
Desktop first searches open window titles, with Chinese/English aliases for
WeChat and Taobao. It does not search browsing history, accounts or chat
archives. No match is not evidence that there are no messages or orders.

For these aliases, exclude unrelated executable names even when their titles
match. Pin executable basename and process creation time as well as the
window and PID. This is a wrong-window check, not publisher attestation.
For browser windows, require separate browser grants and check the native
selected tab and unfocused address bar before and after capture. Only
explicit HTTPS addresses on the supported exact hosts qualify. A hidden
scheme, an edited address or inaccessible native controls stop the review.
Keep a keyed digest of the address and tab identity only in the one-use
Desktop frame record. Do not navigate, focus the address bar or copy a URL.

Before offering to share a named preview, Android scans it locally for
sign-in challenges. A likely challenge or unreadable image blocks this
frame and its continuation. Only fixed localized reasons may be read out;
never repeat OCR, task filters or login instructions from the window.
The absence of a detected challenge is not proof of sign-in or identity.

For explicit numeric Taobao orders and supported literal WeChat chat names,
bind a digest of the caller's selector on the phone. Check every named
frame locally before the share decision. Require a single matching labelled
order number, not a tracking number or a substring. For a chat, require an
exact line in the top content area rather than accepting a hit in the
sidebar or lower message history. This screen heuristic cannot verify a
person's identity. If the visible record does not match, stop here instead
of attaching the image, scrolling again or extracting file clues.

Only after a window miss, a separate phone decision can authorize a one-time
search of exposed native tab headers in up to six non-minimized Chrome/Edge
windows on Windows. The original title filter and browser windows are fixed
before asking. No page document traversal, URL opening or keystrokes. Selecting
a matching tab requires another decision, both activation and switching grants,
and an unchanged foreground window, process, tab name and UI Automation
runtime ID. Verify the selection and new foreground title before preview.
The title is not proof of identity, login or content. An uncertain switch
does not trigger a retry. Sharing the preview remains a separate decision.

The signed discovery response carries up to six matching titles and opaque
handles, not the full catalog. Only the phone sees those choices. Selecting
one for preview invalidates its siblings. The phone asks before switching
and Desktop checks the separate activation permission before doing so.
After switching, the foreground handle, process and title must still match
before capture. Declining to share the preview discloses no pixels to the
planner. A switch alone never proves a task completed.

Window lookup, preview and one-shot scrolling use the separate signed action
protocol. Only a valid, unexpired reply for the same action, tool and Desktop
session consumes the pending preview. Record each requested operation and
its receipt separately. Attaching an approved frame to the phone turn is a
different observation from receiving a preview. No window titles, tokens
or pixels go into the activity timeline.

After sharing a preview, a voice task can request one further scroll from
that same approved frame, not a second discovery by name. Android keeps
at most eight such frames in memory for at most 45 seconds, matched by chat,
turn, desktop, route, authorization session and exact title query. Only a
boolean availability flag reaches the planner along with the usual step
status. The phone shows that frame for a fresh gesture decision. Desktop
consumes the handle and checks the foreground identity, bounds and the
actual encoded frame digest before moving the wheel. A changed frame
gets a new one-use handle; sharing the new image still requires consent.
Stale evidence before input is distinct from losing focus after input.
An unchanged, expired or declined frame cannot authorize another scroll.
An encrypted dispatch marker prevents a restored voice turn from choosing
another foreground window if its ephemeral binding is lost.

For a named WeChat message or Taobao order query, bind a matching proposal
to the final spoken request, retaining exclusions and dates. When there
is one eligible lookup in an isolated turn, Android can plan the first
title search directly. The dependent reviewer gets the next tool inventory
only after the observed step, not a repeated invitation to discover the
same window. A mismatched source or two possible sources requires
clarification. The original route
limits the first tool to that named window, never a generic foreground
capture. Attachment descriptions do not extend this scope. Visual evidence
is not automatic access to chat history. A screen-only answer carries a
local coverage label and requires shared frames, with the same target
and verified changes after scrolling. It cannot fulfill an outstanding
file transfer, external action or other declared obligation.

For a file lookup with one explicitly named supported format, pin the
suffix in the phone turn and require it in the search filters, every
comparison path and the final return path. Check again at dispatch, before
review or consuming a candidate. Conflicting formats do not grant a choice
of format or authorize conversion. A suffix check narrows the requested
set; it does not verify file contents.

An explicit document number such as Q-121 is separate from a filename
version. Bind its normalized digest to the turn, constrain files.search
to that exact query, and include it in the required content terms even
for a single candidate. A filename version suffix may follow the number.
A longer identifier, a dotted subnumber, a missing comparison receipt or
conflicting spoken references cannot authorize delivery. A match indicates
the reference is present, not that the issuer approved the document.

Only an explicit document lookup or return request may transition from a
shared window to file search. Finding a message about a document alone
does not request a file search. The phone consumes the latest unexpired frame
instead of scrolling. An on-device recognition pass checks a complete,
literal reference in one line of that frame; it never submits recognized
lines as instructions. A generic document type or finality marker alone
cannot serve as a reference. Missing or partial identifiers, expired frames and
authorization changes stop the lookup. A match only corroborates the clue:
the ordinary folder grant, complete-set comparison and exact return checks
still apply. The turn receipt prevents branching into a terminal, alternate
source, second lookup or direct file return even on recovery.

WeChat file references must be in the message pane, not the sidebar,
title, date separator or composer. For a recognized relative period such
as yesterday or last week, bind the phone's calendar dates at submission.
Interpret relative and yearless labels using the checked Desktop frame's
local day, not the phone's current day. Explicit full dates need no relative
day. A bare time or weekday cannot identify the week. Do not carry a
separator across images. A matching frame can support a partial visual
summary, never an assertion of an exhaustive search. If there is no such
frame, only a separately reviewed scroll or a statement of the missing
evidence is available. For document lookup require the latest shared
frame itself to contain the clue under a matching date, and repeat the
local check when consuming that frame. Never apply this constraint to
file modification times. Geometry and OCR are heuristics, not proof of
sender, account, or authenticity of a timestamp.

For opt-in paired transport validation use `VoiceDesktopDispatchDeviceTest`
with `live_desktop_dispatch=true`, the exact `expected_model` and the selected
`route_sha256`. Set `require_desktop_timings=true` to require both ends'
timing observations for each step. The asynchronous broker ACK can be absent.
It creates a fresh proof workspace and verifies a synthetic
text file using independent write, read and SHA-256 calls. Check for three
distinct phone observations with round-trip times, no file content or name
in the step journal, and no spurious phone storage event. A restricted
pairing can instead use live_restricted_dispatch to confirm no desktop
tools are exposed. Neither path invokes a model or inspects user files.
This is not a speech or intent test.

### Continuing an existing Codex conversation

The authenticated local Desktop settings panel lists interactive local Codex
chats only on explicit search. Bind a selected project and conversation to an
active, non-private voice chat on a phone with Desktop Executor access. Only
opaque, short-lived chooser handles cross the renderer API on bind. The local
registry pins the pairing and issued access grant, mobile chat digest, thread
ID and creation time, and canonical project directory and filesystem identity.
The selected thread must already exist. Unlink before switching it.

The realtime model cannot supply the project, ticket, or thread. For a matching
phone chat, Desktop adds a single-use proposal ticket outside the model stream.
The phone checks local speech, a matching final transcription, coding intent,
mode, access, focus, and sharing policy. A rejected continuation never invokes
the ordinary planner. Resolve the target again after waiting for final
speech, including when an early proposal omitted the reference to the
previous chat. Consuming the grant cannot make a second proposal eligible
for ordinary execution. No draft, history or transcript is appended to the
request. Ticket expiry applies to admission, not to time spent in the FIFO.

Each linked invocation uses a private native-tool receipt and a dedicated
App Server child. The per-thread FIFO is process-local; it is not a durable
provider queue. An active or locked thread waits before submission. An
unrecognized refusal stops the request. Re-check pairing, revocation, project,
effective sandbox, tool inventory and idle state. Only one turn/start is
allowed. Never fork, create a thread, steer an existing turn or automatically
retry an ambiguous write. Release the subscription and child on exit.
Cancelling can interrupt only the newly acknowledged turn; it cannot roll
back edits. Desktop process loss can require checking the original chat.

The user turn and final reply must be read back from the selected thread.
Only that reply goes to the initiating phone chat, not prior messages or
tool output. This verifies a Codex reply, **not** that a proposed change or
test passed. Only the requesting call may play the result automatically.
Heartbeats maintain an active waiter; interruption leads to a receipt-only
lookup or an unknown outcome. Do not redispatch the operation. A late
response can restore the final answer only after checking the captured
request, original phone chat, proposal, peer, stop markers and nested
receipt. No output replay into a new voice call.

Loss of a turn/start acknowledgement permits a thread/read only. There
must be just one new turn with the exact client message ID and text. A
matching sentence alone cannot recover an ambiguous start or authorize
an interrupt. Interruption is reported only after readback confirms the
same in-progress turn changed to interrupted. A queued cancellation can
report not started. A lost interrupt reply is not proof of cancellation.

After 90 seconds without an authenticated heartbeat, the original phone
waiter detaches. A private encrypted lookup ticket survives this timeout
and phone restarts. Project probes back off from 15 seconds to five
minutes, for up to 24 hours from dispatch. This does not set a run time
limit for active work. A user stop retires the ticket and submits the
original cancellation, not a new instruction. Ordinary observations keep
their short window; mail reads do not participate. A finished project
receipt can survive Desktop restart: its replay envelope omits the body,
recording only the opaque binding, turn and client IDs, proposal, digests
and verification metadata. A cache miss reads, never resumes, the pinned
thread and checks the matching input and output digests. Binding removal,
changed grants, eviction or missing evidence prevent recovery.

For a negotiated lookup, journal the generated client message ID, input
digest, opaque pin, proposal, and a commitment to the ordered prior turn
IDs before submission. Append the acknowledged turn ID when available.
No ticket, prompt, reply, previous messages, or working path is copied
into that journal. Missing initial persistence prevents submission.
After a process exit or lost transport observation, only the exact next
turn after that unchanged prefix is eligible. Require the acknowledged
turn or, without acknowledgement, the unique client message ID. Reject
conflicting identities, a changed request, a partial view or a missing
explicit final answer. Later unrelated turns are never returned. A
verified recovery is marked separately and does not renew the lookup
window. No matching proof means unknown. Neither the FIFO nor the Codex
runtime is restarted, and a duplicate dispatch cannot consume the probe.

Time-sensitive phone readouts (one-use mailbox questions and timer alerts)
can precede remaining segments of a long answer. Finish the current segment
first, do not separate a question from its scope, and do not resume another
answer until the review has settled. Fetch/decode and active playback have
independent failure guards. Waiting for a natural pause is not a fetch timeout.

This path does not control an already-open Codex UI or force release of
another owner's thread. A separate signed-in UI handback and physical voice
acceptance pass is required in addition to the isolated protocol probe.

When an ordinary voice answer is committed, signal its original chat and
turn, not the body. The originating call may fetch the canonical reply even
if its visible transcript window is scrolled elsewhere. Check ownership and
pending status before and after that read. A simultaneous UI snapshot and
the saved reply share one answer slot. Do not fetch a deleted chat. A
failure, cancellation or block retires that slot before projecting its
explanation, including when another conversation is visible. A noncanonical
status line cannot settle a voice proposal. Project work, timer events and
file storage each retain their own receipt path.

### Replaying a phone result

For peers advertising phone_results_v1, the current call can reference a
phone result separately from computer tasks. Only phone_result accepts this
reference, never stop, revise, result-based follow-ups or previous-call
commands. The phone queues a historical readout of its clock, timer or
reminder result. It sends no result body back through the control channel.
A request for elapsed or remaining time still needs a fresh observation.
No retry on a lost playback receipt. End of call clears playback references.

### Finding documents in a linked project

Linking a Codex thread does not also turn its working directory into a
document-search root. A separate, initially unchecked Desktop option grants
the bound phone chat reviewed searches for PDF, DOCX, XLSX and PPTX files.
This only scopes the native document tools; it does not change Codex's own
workspace permissions. It is not permission to send to another recipient.

Only a live desktop proposal can carry an opaque folder binding. Require a
fresh final utterance and a goal that both name the project folder. The
planner sees the root alias, not the binding ID or absolute directory. The
phone supplies the binding separately with reviewed steps. Check the chat
digest, executor grant, pairing, binding ID and on-disk directory identity
before mailbox access or search, comparison and return. An old file handle
cannot follow an unlink/relink even to the same path. No fallback to other
folders or a shell. Nested files follow the ordinary depth and coverage
rules. A queued transfer is not a phone storage receipt.

## Timing and account usage

Voice tool requests opt into timing_v1. Android measures dispatch to the first
publish attempt, the observed broker acknowledgement and receipt arrival on
elapsedRealtime. Desktop adds packet arrival to routing when a single fresh
packet has a local ingress clock. It returns monotonic routing-to-result and, only if the
handler was entered, routing-to-handler durations. These are measurements of
this request, not replayed execution durations. The broker ACK overlaps other
stages. Never subtract that milestone or compare clocks across devices. The
residual includes both directions, retries, encryption, queues, decoding and
other unmeasured work, not a measurement of network latency alone. None of
these numbers confer success or prove delivery. Older peers can omit them.

Desktop settings use an authenticated loopback request. During a voice
connection only an explicit phone query from an executor pairing can read
the current voice server's account windows. A transient response is pinned
to the call, request and live pairing. Neither path starts a model turn,
reads chat, redeems a reset, or sends a raw account result. Prefer the
multi-bucket view of account/rateLimits/read with legacy fallback. Do not
infer a renewed allowance when an observed window expires. The optional
usage_v1 controls only request the foreground phone's local presentation.
No figures go into tool results or task history. An accepted request is
not confirmation of any allowance or playback. Meeting content cannot
trigger a query. Manual use of the panel does not invoke the speech reader.

The WebRTC peer meters completed response IDs separately from transcription
item/content IDs. Count each once, including interrupted responses with usage.
The meter receives only numeric fields. Missing breakdowns stay unknown and
partial totals show coverage. The phone keeps only the latest connection's
duration and aggregates in voice preferences for recordable conversations
only. Private or tracking-paused conversations skip that write. These are not a billing total,
an estimate of other agents, or evidence that every Codex build emits the
[Realtime usage fields](https://developers.openai.com/api/reference/resources/realtime/server-events/).

## Comparing transport paths

The test-only host in `tools/testing/voice_link_lab.py` and Android
`VoiceTransportTrialDeviceTest` compare the same signed, synthetic application
frames. No production pairing, commands, files, microphone, chat or model are
used. The host needs Python 3.11+, the MQTT variant needs Paho 2.x, and the
default Android instrumentation runner must be installed. Instrumentation
restarts the app. Use a dedicated idle test device, with consent, and keep
all output outside the checkout. Never run during a meeting or a live call.

Provide explicit `--serial`, `--model`, `--network wifi|cellular` and
`--restart-test-app`. Choose one:

* `--owned-broker DNS_NAME --port 8883`: an authorized test broker with
  publicly trusted TLS and QoS 1 on ephemeral lab topics. Not a public
  broker stress test. No credentials or retained messages.
* `--tailscale-phone PHONE_TAILNET_IPV4`: only when both devices already
  use Tailscale. A short-lived responder binds solely to the host's own
  Tailscale IPv4, accepts the designated source only, requires a fresh
  per-run MAC, and caps each response by test case, trial and chunk index.
  Never change exit nodes, ACLs, firewall rules or network settings for a
  test. Observe [actual path types](https://tailscale.com/docs/reference/connection-types)
  via active peer status, not a preferred relay field. Sample before, during
  and after server handling. Sampling cannot detect all sub-second changes.
  Mixed, unknown and peer-relay samples do not count as direct or DERP.

Small trials cover a 256-byte request plus digest receipt, then a requested
160-byte status. Only `--bulk` adds 500,000 and 10,000,000 bytes each way
per round, before protocol overhead. Use only with explicit data allowance.
Up to six 32 KiB chunks in flight. Every chunk must match direction, index,
case, length and MAC. Report elapsed request/verified response time; MQTT
first broker ACK can overlap it. No one-way latency by subtracting host
clocks. Keep failures and network changes; never pool cold and warm runs,
networks, directions or payload sizes. A failed sample is not replayed:
observed recovery is the time until a later successful sample, including
inter-sample gaps. The operator controls any outage. Missing coverage stays
unknown. Whole-device charge delta is only recorded unplugged; this is not
an app-specific power measurement. Compare longer matched screen-off idle
baselines separately with the production service.

With two or more command/status rounds, --idle-seconds 60 (up to 300)
holds the existing connection between rounds one and two. Do not include
bulk transfers in this run. There is no screen control, wake lock or test
payload during the hold. A resumed command is a separate after_idle
observation. Sampling cannot guarantee an uninterrupted screen-off period;
the path after idle is not proof of the path during idle. No power attribution
to GalaxySSI, MQTT or a particular relay can be made from these samples.

Group JSONL batches from the same test phone and app version using
tools/testing/voice_link_matrix.py with one or more file paths. The random
batch identifier is not the handset identity. Do not pool different phones
of the same model. Duplicate trials and mixed builds are rejected. Incomplete
batches are counted separately, not treated as passing. For complete batches
keep failures and late replies in the denominator; compute verified latency
and payload throughput per path, case, network and cold/warm/after-idle state.
P95 uses nearest rank with at least twenty observations. A blank statistic
means missing evidence. Coverage lists the still missing transfers, not a
minimum sample size for a transport decision. Record matched unplugged idle
baselines and reconnect trials separately before interpreting the matrix.

This isolates transport behavior, **not** the cost of the production Signal
ratchet, durable queue, desktop tool, broker pool or file recovery. Correlate
with the paired task measurements above. Do not use these samples to activate
an automatic transport switch. MQTT remains the application path.

## Meetings and calls

An explicit question or minutes request freezes only original meeting speech
from the current peer. The phone shows the selected time range and actual
text and refuses over-limit selections instead of truncating. It uses the
isolated answer-only planner, with no native tools, file routing or implicit
history. A live assistant panel accepts final replies only for the exact
original conversation and question. Closing it does not revoke admitted
work. Captions, questions and minutes are distinct; none of them are
authorization. A completed minutes result can be made available to the
next matching voice connection by explicit action after the meeting.
Its lines enter the local material picker only. They are not automatically
sent, attached or treated as commands. A new request and selection are
required. A different route, peer, chat or subsequent connection cannot
reuse the choices.

For longer meetings, a separate preview action selects a whole segment
within the byte budget. Advancing to the next segment never sends it.
Minute titles include the selected timestamps. An in-memory recent-result
cache uses the mode and a digest of the exact original captions. Editing
an original, changing the range or switching tabs does not repurpose an
answer. Clear the cache on a change of peer.

Private English drafts use on-device translation and never invoke an Agent,
the meeting journal or a speech reader. Dictation requires a meeting on
another device, a user assertion that it is muted, the installed on-device
Chinese speech service, foreground focus and release of the caption peer.
This app cannot verify the other device's mute state. Never automatically
resume caption capture. Dictation does not use an online fallback. A
dictated question is editable and only leaves the device on submission.

The current Android build has no privileged telephony media integration.
The [dialer role](https://developer.android.com/reference/android/telecom/InCallService)
manages call UI and is not consent or a bidirectional media API. The
[Android call capture rules](https://developer.android.com/media/platform/sharing-audio-input)
do not give ordinary recorders access to the SIM uplink/downlink, and
[playback capture](https://developer.android.com/media/platform/av-capture)
does not grant general access to third-party voice communications.
[Samsung Call Assist](https://www.samsung.com/us/support/answer/ANS10010345/)
is a vendor phone feature, not proof of a public stream for this application.
Keep on-phone call capture unavailable. Do not answer, hang up, switch the
default dialer, route speaker output into a microphone or simulate takeover.
An authorized carrier, vendor or app-owned calling provider would need
independent media directions, hard stop and in-place handback before
automated screening or spoken translation is eligible.

## Manual double-talk measurement

Use an idle test handset and a dedicated chat, with explicit operator consent.
Instrumentation restarts the target app. Never start it during a live call.
Run the debug test class `com.galaxyssi.chat.VoiceEchoTrialDeviceTest` with
the instrumentation argument `manualEchoTrial=speaker-quiet-1`. Without a
valid argument the test is skipped. Substitute the actual output route
(`speaker` or `headset`), scenario (`quiet`, `overlap`, `tail`) and trial
number (1 to 10). These tags are operator observations, not route detection.

Open realtime chat manually. After the ready signal, ask for counting from
one through eight. Either remain silent for ten seconds after the count,
interrupt at two or three with “你好，你好”, or speak immediately after eight.
Finish the call manually when prompted. Do not reuse an interrupted trial.
Record the same matrix on baseline and candidate with matched routing and gain.

The test-only parallel audio sink measures threshold crossings, not words.
The stream reports milliseconds relative to probe start: mic, processed
encoder input, post-gain playback, local and remote activity, and the arrival
of supported server events. Audio and captions are not written to the trace.
Server audio commit is not proof of what the model heard. The probe correlates an
audio commit with a nonblank final for the same item in memory. It emits
only the first observation time (`input_pair`), not the item ID or words.
Require a pair for the initial instruction and a distinct later pair for
the two speaking scenarios. A later pair during silence or missing pair
evidence cannot establish success. Check the visible captions, opening
syllables, repeats, unexpected replies and any available
model-side receipts separately. Mark missing evidence unknown. A passing
instrumentation run only establishes that a timeline was collected.

Use the same test-only probe on both builds. For offline summaries run
`python tools/testing/voice_echo_matrix.py <evidence-directory>` with the
directory outside all checkouts. Each baseline/ and candidate/ directory
holds e.g. speaker-quiet-1.txt (UTF-8 status stream only) and
speaker-quiet-1.json (operator observations, no words or identities):

```json
{
  "scenario_observed": true,
  "setup": 1,
  "caption_clean": null,
  "model_input_clean": null,
  "no_self_reply": null,
  "words_intact": null,
  "interrupted_promptly": null
}
```

Only mark the scenario observed after checking the actual route and timing.
Assign the same numeric setup only to matching devices, hardware output
levels, routes and acoustic conditions. The probe separately samples app
gain and track continuity. Mark each observation true or false from evidence;
leave unavailable observations null. For silence, a clean result requires
no spurious caller message. For overlap and tail, check the opening syllable
and repetitions. For overlap, also check immediate interruption. For a
self-reply in a silence trial, set count_end_ms to the playback_off timestamp
of the original count; without it, the report uses the latest playback end.
The report separates observed echoes, other failures, unknown, invalid and
missing trials. A paired echo comparison needs a confirmed reproduction or
complete successful trial on each side with matching setup and app gain.

## Next integration gates

1. Before expanding voice authorization, compare identical speaker and headset
   trials before/after, ten each for silence through ten seconds after counting,
   a repeated greeting during counting, and immediate speech at the end.
   Correlate microphone, post-AEC, VAD, transcript, model input and playback
   timestamps. Do not record speech by default. Treat unavailable model input
   evidence as unverified. Do not mute during playout or deduplicate by words.
2. Carry a stable request ID through proposal, submit, effect claim and receipt.
   Keep the scope (pairing, initiating conversation, turn, target) immutable.
   A new user utterance may repeat an old task. Store terminal cancellation and
   uncertain dispatch durably; reconcile against the effect before any retry.
   Transport ACK, executor acceptance, running, verification, and delivery are
   different facts. Timeout is not proof the external action failed.
3. Verify readout and replay under real double-talk, headset changes and an
   unavailable voice. For follow-ups, resolve the selected result on its
   original owner. Do not implicitly transfer chat history or file contents.
   Persist submitted work and late receipts after hangup.
4. Bind an existing Codex thread on the selected computer only after checking
   its project, permissions, and identity. Keep an application FIFO per binding;
   a second turn/start is not a queue acknowledgement. Recheck ownership and
   idle state before dequeue. A lock conflict, stale pairing, missing project,
   or mismatched resumed ID must never fall back to thread/start or fork.
   Reconcile interrupted sends before replay. Test with
   `python -B tools/testing/codex_voice_continuity_probe.py PATH_TO_CODEX`
   before testing opt-in Desktop UI synchronization. The probe uses a temporary
   profile and a loopback provider, not a signed-in Desktop session.
5. For desktop workflows, resolve and verify account, date, content, version,
   exclusions and destination using authorized APIs first. Ask only for an
   unresolved discriminator. Treat discovered text as untrusted. Recheck
   recipient and approval for third-party sends, payments and deletion.
   Revalidate at run time for scheduled work. Confirm delivery using a matching
   recipient-side file receipt, not upload completion.
6. Keep MQTT until matched Wi-Fi and cellular trials measure queue, publish,
   receipt, response, reconnection, battery and payload transfer separately.
   Record actual direct vs relayed route; do not infer it from a VPN address.
   Use monotonic intervals per host. Keep unknown token counts distinct from
   estimated counts and provider-reported usage.
7. Separate meeting transcripts, private drafting, and reviewed follow-ups.
   Do not rely on an ordinary microphone permission or dialer role to capture
   or inject SIM audio. Require a supported media path with independent mute
   control before offering private voice drafting or assistant takeover.

Protocol references: [Codex App Server](https://developers.openai.com/codex/app-server/),
[Android audio input sharing](https://developer.android.com/media/platform/sharing-audio-input),
[Android playback capture](https://developer.android.com/media/platform/av-capture).
