# Desktop capacity and paired agent discovery

The authenticated `connector_status` payload may include
`desktop_capacity_v1`. The phone checks `desktop_id` against the sending
pairing and stores samples by desktop and client route. Short agent IDs
belong to the announcing desktop; a matching agent name is not a device ID.

| Field | Meaning |
| --- | --- |
| `measured_at` | Sample time in Unix milliseconds |
| `interval_seconds` | Expected reporting interval in seconds |
| `active` | Running tasks |
| `pending` | Queued tasks |
| `slots` | Worker capacity shared across this computer |

Counts are nonnegative. A computer with no free slots or pending work is
full for automatic selection. A sample expires after three intervals
(minimum 120 seconds); ignore samples over 60 seconds in the future and
older samples while the current one is fresh. A pairing without a sample
continues to use the existing agent status policy.

With unchanged agents, `reason: "capacity_heartbeat"` permits a non-durable
update without `connector_agents`. Absence of the catalog is not a removal
of agents, tools or other capabilities. Full announcements still refresh
the roster. Capacity is a routing hint only, not an execution grant, a
provider quota check or permission to retarget a manually pinned request.
