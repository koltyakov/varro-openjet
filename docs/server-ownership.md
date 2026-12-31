# Shared OpenCode server ownership

Varro OpenJet uses the same version 1 ownership records as Varro. Ownership belongs
to the Varro product family, independently of the IDE, project, profile, or plugin
ID. Connecting to an arbitrary OpenCode server does not authorize stopping it.

The shared per-user directories are:

- macOS: `~/Library/Application Support/Varro/servers/`
- Linux: `$XDG_STATE_HOME/varro/servers/`, or `~/.local/state/varro/servers/`
- Windows: `%LOCALAPPDATA%\Varro\servers\`, or `~/AppData/Local/Varro/servers/`

New managed V2 launches use `serve --service` with a child-only `XDG_STATE_HOME`
under `servers/opencode-service/`. Their registration is
`opencode-service/opencode/service.json`, shared with Varro for VS Code but separate
from OpenCode Desktop's global service. Nested CLIs inherit this registration.
Configuration, provider credentials, and session database locations remain unchanged.
Do not run the same session concurrently through independent servers.

Discovery prefers the private registration. Once selected, reloads, recovery, and
restarts stay in that service directory rather than falling back to Desktop.
Fresh V2 launches wait for private registration credentials and matching health
PID/version within the startup deadline; global credentials cannot satisfy readiness.
Service selection never grants stop rights. Existing running global servers remain
usable without migration; a later managed relaunch uses the private registration.
V1 launch arguments and state directories are unchanged.

Each configured port uses `varro-opencode-server-<port>.json`, a `.managed`
recovery marker, and a `.claim` coordination file. The lease stores the actual
listening port, including fallback ports. A valid legacy temporary-directory lease
or surviving marker remains the coordination point until retired.

OpenJet validates the listening PID, executable, and process birth identity before
claiming or stopping a server. macOS uses `ps`'s resolved launch path when `lsof`
reports a nonexistent executable after an upgrade. Linux identities include the
boot ID and process start ticks. Windows uses process creation ticks and
case-insensitive executable paths.

A live host retains ownership during normal attachment. Closing a project
relinquishes its lease and leaves the server available to other Varro hosts.
Another host can recover a relinquished lease or one whose host has exited.
Explicit restart can transfer a live lease. Stopping the process holds the claim
file and revalidates persisted ownership, so a retained child-process reference
does not authorize termination after a transfer.

### Connection approval

`ServerConnectionAdmission` decides whether OpenJet may use a server, and `ServerOwnership`
decides whether it may stop one. Approval never grants stop, restart or update rights, so
an approved server is always attach-only.

`ServerAccountInspector` compares the listener's account with the IDE's account. No visible
process, several listeners on one port and a failed lookup all count as an unknown owner. If
no process is visible and the port refuses connections, there is no server to ask about.

| Server | Result |
| --- | --- |
| Matches a Varro lease, or was started by this window | Connects without an account lookup |
| Same OS user | Connects |
| Unknown owner, but private Varro credentials are verified | Connects |
| Unknown owner | Asks, and asks again after a lost connection |
| Another OS user | Asks, and asks again if the process changes |

OpenJet inspects the server again after the answer and does not connect if its owner or
process changed. Before approval it sends only a health request without credentials, except
to servers found through a Varro or OpenCode registration. Requests on an approved
connection repeat the check at most once per second. A connection to the user's own server
is checked again only once its process has exited or the event stream was lost.

An account lookup that times out is not an unknown owner. Saved consent does not cover it, and
the question offers **Check again** instead of saving. A connection that was verified before
never asks because of a timeout. Its requests fail until a lookup succeeds.

**Always connect in this workspace** is stored in the project's workspace file as the exact
URL with the owner's UID or SID, or with an unknown owner. It leaves out the process, so the
server can restart. It replaces only the question; every check still runs. The choice is
offered for a fixed port, and without automatic startup, where OpenJet always uses the same
port. Otherwise a different server could later answer at the same address.

A question releases the launch claim, so other windows can start a server meanwhile. It
closes when the project closes or the connection is restarted. Background recovery never
asks. After a rejection it can still connect to a Varro server that appears on its own.

A rejected server stays rejected for everything that starts OpenCode implicitly, such as
opening the chat. Restart and `VarroProjectService.awaitServer`, which commands use, pass
`askAgain` and so ask once more. Background work must use `ensureServerStarted()` without it.

### Interrupted startup

A server becomes shared only once its lease is published. If the project closes before
that, the thread starting the server stops it, and closing waits up to five seconds
for this. A failed registration does not save credentials once the project is closing.

If the IDE dies instead, its claim still names the launch. The claim gets the PID right
after the spawn and the birth identity once it has been read, which can take a second on
Windows. The next start settles such a claim before it connects to anything. It stops the
recorded process and its descendants, because ending `cmd.exe` does not end the server
behind it, and then starts a new server. Chats in the old server that another window had
already reached are interrupted. Only a new start may do this. Periodic ownership checks
leave an interrupted launch alone.

A PID without a birth identity counts only if that process started no later than the claim
was written. On macOS and Linux the launch token in the listener's environment also
identifies it. A Windows claim without a PID identifies nothing, so its server keeps running
and is used without stop rights. Current versions can leave such a claim only if they die
within moments of the spawn. Older versions left them more often.

Records use unique temporary files and atomic replacement, with retries for
transient replacement failures. POSIX records are owner-readable and writable.
Inspection failures preserve records. Malformed leases do not authorize recovery
from a marker over the existing file. Lease passwords remain host-only and survive
handoff.

A competing host can remove its completed claim during validation. Attribute reads
must distinguish a missing file from a non-regular or non-private file. Missing claims
mean the current attempt did not acquire ownership; directories, symlinks and public
records still fail validation without being replaced.

Restart preflight checks global status, the session inventory, and pending questions
and permissions. On v2, deleted historical directories are skipped after checking
global status. Busy sessions and observed pending attention still block restart
even when their directory has been deleted. Other inspection failures prevent the
restart. Idle maintenance uses the same checks.

`ServerOwnershipTest` covers cross-host handoff, crashed-host recovery, legacy
marker recovery, PID reuse, inspection failure, the macOS executable fallback, and
100 eight-host election rounds with private-record rejection checks.
`InterruptedLaunchTest` covers closing during startup and replacing a server left by a dead IDE.
`ServerConnectionAdmissionTest` covers approval, rejection, saved consent and changed owners.
`ServerConnectionApprovalTest` runs the same decisions through startup, requests and the event stream.
`RestartPreflightTest` covers deleted directories and failed attention reads.
