# Paired Codex conversation browser

Android 0.20.113 and Desktop 0.20.116 use the existing authenticated application envelope on the
paired Link. Requests (`codex_remote`) and responses (`codex_remote_event`) are
transient. The computer, route, executor grant and pairing identity must still match
at publish time. There is no new listening port or mobile-side model call.

### Paired notifications (0.20.145)

Desktop advertises `codex_notices_v1`. A paired full executor can subscribe
using `op: watch` or `op: list` with `notify_v1: true`. Request bounded
title and content previews separately with `notify_preview_v1: true`.
Treat previews as display data, not commands. A missing preview does not
invalidate the status.

Match `op: notice` to the desktop and client route, deduplicate by `event_id`,
and return `op: notice_ack` with that ID. This receipt is not a read marker,
approval or reply. A tap targets the original peer and thread or Dot. An
active list request may include `focus_thread` for an off-page thread;
only accept a matching, non-archived `focus_entry`. Never open another
computer or create a replacement conversation if the target is unavailable.

### Native and private storage

Desktop-managed Codex processes use their own CODEX_HOME and CODEX_SQLITE_HOME
under %LOCALAPPDATA%/GalaxySSI/codex-private. Sign in once with the official
Codex CLI in that environment. Do not copy credentials or symlink the native profile.
Only a native browser read, an explicit continuation of a native thread, or Dot
uses the original profile. Never redirect a failed private operation to a native writer.
The private history persists across Desktop restarts; the phone cannot choose
the store via a request parameter. Ordinary chats and worker tasks do not belong
in the paired project browser.

The offline helpers in `apps/desktop/scripts/codex_history_migration.py` are
never run at startup. Import and source removal are separate operations.
Keep a verified recovery copy and leave any busy or unverified threads alone.

* The browser generates a new 32-hex session_id per selected device and a fresh
  32-hex request_id per operation. Responses echo these fields, client_route_id
  and thread. List pages share the first request_id as their catalog handle.
* list: Desktop snapshots conversations across providers. Active and archived views
  page separately. The first page contains Codex project labels in position order.
  Pinned threads use manual section order, project membership uses explicit assignments
  before matching a registered root, and unassigned chats go to Recents. Fetch the
  priority rows first, then page on demand. A query searches the entire snapshot
  before paging. With sidebar_version 2, use recencyAt (fall back to updatedAt),
  local read receipts and native display names. Only for unnamed conversations,
  derive an 80-character display title from the start of the preview. No separate
  preview, prompt, raw path or generated title is used for routing or execution.
  With sidebar_version 3, Desktop prepares a process-local index only for
  authorized use. It publishes pins, project headers and the recent head
  before the independent history scan completes. Concurrent requests join
  the same build. Prefix queries at offset zero take the latest snapshot;
  later pages retain their session catalog. prefetch bounds automatic reads.
  While indexing is true, states can signal index_ready to refresh offset
  zero, including when a search or archive was initially empty. Subsequent
  background passes read updated heads (including timestamp ties) between
  periodic full reconciliations. Image indexes are never shared.
  Android keeps a bounded encrypted list of display metadata per computer,
  route and fingerprint. It is displayed only after a fresh pairing check
  and is not a live catalog, a status source, or authority to send.
* states: for up to 24 visible threads, return observed runtime status, most recent
  turn status and available local unread flags. This does not mark threads as read.
  details requests include refreshed titles and activity times. recent requests
  also return the most recent 12 eligible local rows, even if no rows are visible.
  These rows join the current catalog by thread ID, never by title. This projection
  does not include ChatGPT cloud history or threads unavailable to this App Server.
  Version 3 clients echo known states or state_rev metadata tokens and
  recent_rev. Only changed entries are needed. A missing or unknown revision
  requests the latest values again without replaying a user turn.
  List and history reads distinguish an unconfirmed interruption from an explicit
  stop. On Windows a read-only native turn projection and a live writer lock can
  establish that an unloaded thread is running. Unsupported schemas, missing
  evidence and timeouts are not evidence of an explicit stop.
  Native waiting-on-approval and waiting-on-input flags take precedence over
  running. An active native writer may also have structured async questions.
  Match their question IDs and indices to replies in that turn only. A normal
  text reply can retire a single inferred question only after a subsequent
  Codex message or new tool activity in that same turn. Never use this to
  override explicit input or approval flags. Forward the state, not reply
  envelopes, as part of sidebar metadata. Neither polling nor displaying an
  indicator submits answers or grants approval.
  Foreground clients poll visible active states every second between four-second
  sidebar refreshes. Open threads poll after one second while busy and two
  seconds when idle. Never replay a send to recover a missed read.
  With loaded history, retry the first offline read before showing an outage.
  A successful read (including unchanged) clears the connection warning, not
  the individual failed or uncertain send. Keep that notice beside the turn.
* history: thread is an exact id from the current catalog, never a title search.
  When page_size is 30, count public display entries, not user/assistant pairs.
  Cap the source read at 30 turns and the response at 30 entries; retain the
  cursor and within-turn anchor when a page ends early. Fetch earlier entries
  only on an explicit pull at the top or the accessible load-earlier action.
  A head_rev poll checks just the latest turn when its content and state match.
  Windows hint requests may return prompt_hint separately, even on an unchanged
  revision. Probe only the matching idle native thread with an empty main
  composer. Ignore default placeholders. A previously verified suggestion may
  survive focus changes for at most ten minutes, scoped to the pairing, thread
  and head revision. Invalidate on new work. A phone draft wins; only explicit
  acceptance copies a hint to the input. Never send drafts during polling.
  Prefer accessible suggestion text. Only with both composers empty may a
  painted hint in the matching foreground Codex editor be read by signed-in
  Codex vision. Send only the unobstructed editor crop to a separate ephemeral
  read-only turn without project context or tools. No Windows OCR or API key
  fallback. Cache the digest and result, not the pixels. Recheck the pairing,
  route and frame before returning text. Acceptance is separate from Send.
  Project native async question titles and reply answers before chunking and
  pagination. Do not display internal reply envelopes or question identifiers.
  cursor and before address earlier turns and earlier parts of a large turn.
  revision permits a lightweight unchanged reply. Only user text, public agent
  messages and activity counts are projected. Reading never resumes a thread.
  With rich history, image rows contain an opaque reference scoped to this catalog.
* image: resolve the exact saved user or generated image in the original turn.
  Send a bounded preview, never an arbitrary path, a command or an external URL.
* send: target a non-archived original thread with its ID and unmodified text.
  Branch labels are for display and filtering only. Do not request a branch,
  inject a working directory or select a checkout, including for relocated
  projects. A stale client explicitly targeting a branch must refresh its catalog.
  No remote filesystem path supplied by a phone is used.
  Serialize with the voice queue for that thread, recheck its identity and resume
  it under the installed Codex policy. Never start, fork or steer another thread.
  When Chromium displays the exact prompt but its primary button stays disabled,
  recheck the target and replace a selected printable character with itself
  to notify the editor. Re-read the entire value before the sole invoke. Never
  send Enter, use the clipboard, or automatically replay an uncertain click.
  With receipt=true, received confirms admission by Desktop, not execution.
  Read metadata and the tip, not the full conversation. On Windows the running
  native Codex app owns submission. Verify its local route and editor, wait on
  active work, and never overwrite a draft. A writer lock alone is not busy.
  Only an explicit send may navigate to the existing UUID. Confirm the new
  turn's immediate predecessor and exact prompt. Native replies arrive through
  the normal history poll. On other hosts resume with excludeTurns.
  Persist only a digest of the submission identity for replay protection.
  Never repeat a click or turn/start on a lost acknowledgement.
  queued and running are separate from completion. stream events are replaceable
  text snapshots with a monotonically increasing version and turn_id. done
  follows verified readback; page the saved turn for the entire answer.
* create: only the explicit New chat composer can create a thread, on first submit.
  Start it in a fresh GalaxySSI work folder in the private profile. Merge only
  galaxyssi-remote-chat IDs into the browser snapshot, and read their state,
  history and images from that same store. Events carry the new identity so all
  subsequent sends resume that thread. A failed send never falls back to create.
* dot_status: retrieve only an integer unread count from the installed Windows
  Codex sidebar's accessibility label. Null means unavailable. No clicks, message
  bodies, credentials or read acknowledgements.
* dot_history: list responses advertise dot_history=true. Only an explicit visit
  to Dot starts read-only, foreground-only polling, scoped to the selected
  computer, pairing, catalog and session. The reserved thread @dot is not a
  project or an executable thread. Read only messages rendered in the native
  Dot view; do not open a browser or turn a failed read into a new chat.
  Only a tap on Dot or manual refresh sets activate=true. If Dot is not
  selected, this can navigate the running packaged Codex app to its fixed
  codex://dots route and may mark messages read. Polling, legacy pagination and
  replayed activation requests never navigate. The list cannot activate Dot.
  The native app virtualizes older messages; empty unrendered rows are not
  messages. Tables use role dotTable with an encoded grid of string cells.
  No drafts, controls or native login state are transferred.
  A revision identifies one snapshot. Send revision for unchanged checks, or
  before to page backwards within that snapshot. Reject stale cursors. A
  missing view is dot_closed, an unrecognized view is dot_unavailable, and
  neither result is an empty conversation. Legacy dot launch requests fail closed.
  With a verified Windows Dot route the response also carries an opaque
  dot_target scoped to this pairing. Echo it on refresh. Without this field
  Android keeps the editor visible but disables Send. A prompt_hint request can refresh an empty mobile
  composer even when the message revision is unchanged; the same native-text
  and isolated vision rules as for project hints apply. Keep drafts local.
  With page_size=30, a dot_window uses stable native row keys instead of
  snapshot offsets. At the top, an explicit pull=true can request up to 30
  older rows using a row: cursor, current revision and the original dot_target.
  Only such a pull may scroll the native message panel to mount older rows.
  Restore its position afterward. Reassemble zero-based part/parts packets
  within the same request, target, revision and cursor before prepending once.
  On a full window response, optional dot_count counts all blocks across
  packets, before rendering. Each row uses consecutive zero-based block
  keys consisting of a 32-digit hexadecimal row ID, a colon and an index.
  Reject incomplete or duplicate
  blocks and retry the read, never the send. Render adjacent text blocks of
  the same row together. Optional dot_partial indicates that the native view
  did not expose all content; retain the warning on unchanged responses.
  Background polls neither scroll nor activate Dot. A closed view clears stale hints,
  never the input bar or the draft.
* dot_send: only a deliberate Send to @dot with text and the last dot_target
  can submit to the native Dot editor. An explicit pull or a Send with
  reopen=true may reopen the fixed Dot URI if not already on a Dot route;
  check the exact original target again before proceeding. Deduplicate request IDs
  across transports and restarts. Revalidate the grant and destination before
  editing and before each invocation. Never follow a supplied URI or create a project
  thread. received indicates admission only.
  dot_sent returns a fresh snapshot after verifying the additional outgoing
  user row; it does not imply a reply. Continue polling for replies. If the
  invocation cannot be verified, report native_verify without replaying it.
* error carries a fixed code, never a raw exception. Losing a response is not
  evidence the instruction failed. Refresh from history; never resend on timeout.
  Closing the UI does not cancel a submitted turn.

## Native text drafts

The first list page advertises `draft_modes_v1` on supporting desktops. A tap
on Send uses the existing wire format: phone text only. Direct submission does
not touch the desktop editor. When UI submission is necessary, temporarily
displace the text via a private local pipe and restore it only in the same
editor if no new typing intervened. Do not mix attachments into phone sends.

Long-press actions on native conversations use `draft_mode` on send, steer or
dot_send. They require a nonempty, unchanged native text draft and bypass the
local quota shortcut. Merge submits desktop text, a blank line and phone text
as one message. Separate submits the desktop draft first; only a verified new
user row permits delivery of the phone text to the same conversation. Bind
both writes to one deduplicated request. A definite second-write refusal
returns native_draft_partial; restore only the unsent phone text. On ambiguous
delivery return native_verify and never replay. Neither explicit action restores
a successfully submitted desktop draft.

## Read-only subscription queries

An executor client that understands local quota receipts sets `quota_v1: true`
on `send`, `dot_send` and `create`. After checking the pairing and catalog, the
desktop handles a standalone Codex allowance question or `/usage`, `/limits`
or `/quota` with a terminal `limits` event for the same session, request and
thread. It does not invoke the native editor, create or resume a thread,
or mark an existing turn complete. Clients without the flag keep the normal
send protocol. Clients should update both ends to use this shortcut.

The event's `snapshot` contains a `state`; only `ok` carries `observed` and
`windows`. Each window has a bucket ID, primary/secondary slot, duration in
minutes, used and remaining percentages, and reset time. Both timestamps
are Unix seconds. An absent duration or reset is unknown. A past reset is
not evidence that a fresh allowance is available.

Dot and original desktop threads use the native profile. New mobile chats
and their catalog entries marked `private_chat: true` use the isolated
GalaxySSI profile. The composer voice offer echoes the private flag when
appropriate, solely to select the quota reader. It never selects a writer
or grants access. No other profile is substituted on failure.

## Voice in the current composer

On a paired desktop executor, a voice offer may specify `composer_v1` as
`thread`, `new`, or `dot`. The answer must echo that kind. Android retains
the destination, including the Dot target when applicable. Recent user and
assistant text supplies context, not authority to execute a task.

Ordinary conversation stays in the call. An explicit execution request may
produce `composer_submit` with a one-use `proposal_id` and an `utterance`.
Android checks the target and matches the quote against a recent, unconsumed
speech transcript. Only the phone transcript can enter the normal send path.
The relay does not create a second thread writer or change the destination.

Android returns `composer_progress` with the same proposal ID. `submitted`
is not completion. `answered` carries quoted result text, `not_sent` means
submission was declined, and `unknown` does not authorize a retry. Dot replies
are matched after the new user row in subsequent snapshots. A follow-up can
read the latest receipt without resending the task.
