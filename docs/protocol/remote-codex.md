# Paired Codex conversation browser

Android and Desktop 0.20.104 use the existing authenticated application envelope on the
paired Link. Requests (`codex_remote`) and responses (`codex_remote_event`) are
transient. The computer, route, executor grant and pairing identity must still match
at publish time. There is no new listening port, credential, or mobile-side model call.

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
* states: for up to 24 visible threads, return observed runtime status, most recent
  turn status and available local unread flags. This does not mark threads as read.
  details requests include refreshed titles and activity times. recent requests
  also return the most recent 12 eligible local rows, even if no rows are visible.
  These rows join the current catalog by thread ID, never by title. This projection
  does not include ChatGPT cloud history or threads unavailable to this App Server.
  List and history reads distinguish an unconfirmed interruption from an explicit
  stop. On Windows a read-only native turn projection and a live writer lock can
  establish that an unloaded thread is running. Unsupported schemas, missing
  evidence and timeouts are not evidence of an explicit stop.
  Native waiting-on-approval and waiting-on-input flags take precedence over
  running. An active native writer may also have structured async questions.
  Match their question IDs and indices to replies in that turn only. Forward
  the state, not reply envelopes, as part of sidebar metadata. Neither polling
  nor displaying an indicator submits answers or grants approval.
* history: thread is an exact id from the current catalog, never a title search.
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
  queued and running are separate from completion. stream events are replaceable
  text snapshots with a monotonically increasing version and turn_id. done
  follows verified readback; page the saved turn for the entire answer.
* create: only the explicit New chat composer can create a thread, on first submit.
  Start it in a fresh Codex work folder. Events carry the new identity so all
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
  codex://dots route and may mark messages read. Polling, pagination and
  replayed activation requests never navigate. The list cannot activate Dot.
  The native app virtualizes older messages; empty unrendered rows are not
  messages. Tables use role dotTable with an encoded grid of string cells.
  No drafts, controls or native login state are transferred.
  A revision identifies one snapshot. Send revision for unchanged checks, or
  before to page backwards within that snapshot. Reject stale cursors. A
  missing view is dot_closed, an unrecognized view is dot_unavailable, and
  neither result is an empty conversation. Legacy dot launch requests fail closed.
* error carries a fixed code, never a raw exception. Losing a response is not
  evidence the instruction failed. Refresh from history; never resend on timeout.
  Closing the UI does not cancel a submitted turn.
