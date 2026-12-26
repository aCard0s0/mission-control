# Mission Control — Architecture

Operations dashboard for [Hermes Agent](https://hermes-agent.nousresearch.com/) deployments.
Guiding principle (see [mission_control_guidelines.md](mission_control_guidelines.md)):

> Read and visualize almost everything. Edit only the smallest safe config surface.

## Modules

```
mission-control/
├── applications/
│   ├── mission-control-fe/        Angular 22 dashboard (zoneless, signals, GSAP)
│   └── mission-control-server/    Spring Boot 3.5 backend (Java 24); `mcpendpoint/` serves the API to agents at `POST /mcp`
├── libs/
│   ├── agent-framework-api/       the SPI the server programs against, and the DTOs both sides share
│   ├── agent-framework-hermes/    Hermes Agent: every `hermes` CLI spelling and in-container path
│   ├── agent-framework-openclaw/  OpenClaw: the same SPI over `openclaw.json` and the `openclaw` CLI
│   └── agent-framework-claude-code/  Claude Code: the same SPI over one `CLAUDE_CONFIG_DIR` per agent
├── pom.xml                        backend reactor: the four libs, then the server
├── deploy/                        compose stack — tailscale sidecar + app
│   ├── claude-code/               the image a Claude Code deploy runs (./mc build claude-code)
│   ├── compose.yml                base stack: no host ports, userspace sidecar
│   ├── compose.local.yml          opt-in loopback port (./mc start --local)
│   ├── acl.hujson                 the tailnet policy that guards the node
│   └── tailscale/                 mounted as /config — serve-https.json, serve-funnel.json
├── docs/                          this documentation
├── mc                             manager script — build + deploy (tailnet or plain)
└── Dockerfile                     combined image (FE + BE, one container)
```

### The server names no agent framework

The server depends on `agent-framework-api` at compile scope and on the implementations at
**runtime** scope, so nothing in it can import a Hermes, OpenClaw or Claude Code class — the
compiler holds the line, not a convention. Each library contributes one `AgentFramework` bean,
found by component scan; another framework is another library and one dependency line.

An `AgentFramework` says how its container is built (`RuntimeSpec`: image, data mount, exec
user, gateway command, reserved mounts), how a fresh one is bootstrapped and judged ready, and
hands over the surfaces it implements: `AgentProfiles` always, `AgentSetup`, `AgentCron`,
`AgentWebhooks`, `AgentFiles` and `AgentRuns` when it has them. `docker/Frameworks` resolves a container to its framework —
the `mc.framework` label, else the image, else `MC_DEFAULT_FRAMEWORK` — and `agents/Routed*`
are the beans the controllers hold: each call is one resolve and one delegate. A surface the
framework lacks throws `UnsupportedOperationException`, which is HTTP 501.

The frontend keeps no table of frameworks either. `GET /api/frameworks` carries each library's
`Capability` set (what to offer) and its `Presentation` (what to call it: the session command the
terminal shortcut types, the names of the three documents, whether the config may be written, the
providers an agent can run on). A framework the list does not carry is treated as Hermes.

OpenClaw's library is deliberately the smaller one: profiles, model, keys, SOUL/MEMORY, skills,
MCP servers and logs. It has no cron, webhooks, setup, sessions, pause or clone surface yet, and
its MCP servers, API keys and logs are container-wide where Hermes' are per profile.

### Claude Code containers

- **The image is ours.** Anthropic publishes none, and similarly named images on Docker Hub are
  not theirs. `./mc build claude-code [version]` builds `deploy/claude-code` and tags it
  `localhost/claude-code:<release>`. The `localhost/` prefix means a host without the image fails
  the deploy instead of pulling that name from a stranger, and there is no `latest` tag because
  updating a container re-pulls a floating one. So an API deploy has to name its `version`. For a
  remote Docker host, push the image to a registry and set `MC_CLAUDE_CODE_IMAGE` to its name.
- **The container idles.** Claude Code has no gateway: `sleep infinity` keeps the container up, and
  an agent runs when someone opens it (`claude-agent <name>`, which the terminal shortcut types) or
  when a [headless run](#where-the-framework-has-no-scheduler) is asked for. `claude-agent` never
  skips permission prompts, and a run never may.
- **One agent is one `CLAUDE_CONFIG_DIR`** below `/data/profiles/`: its own login, settings, skills,
  MCP servers and history. `/data/workspace` is shared, and survives an agent's deletion.
- **Signing in** is `/login` in the agent's terminal, an API key given to the agent, or
  `CLAUDE_CODE_OAUTH_TOKEN` / `ANTHROPIC_API_KEY` as a deploy variable. An agent's own key is in
  `.api-key` (mode 600), which `settings.json` only points at. **A deploy-level `ANTHROPIC_API_KEY`
  overrides every agent's own key** — that is Claude Code's precedence, not ours.
- **Files are written directly, MCP servers are not.** Claude Code rewrites `.claude.json` as it
  runs, so servers go through `claude mcp`; a replacement is a remove and an add, with the old
  entry put back when the new one is refused. Replacing a remote server drops its OAuth login.
- **Sessions are read-only**, parsed from transcripts whose format is internal to Claude Code. What
  the reader does not know it skips, so a release that changes the format shows fewer rows rather
  than an error.
- **What a run may do is in the agent's `settings.json`**: `permissions` as Claude Code reads them,
  and `effortLevel`, which Claude Code itself ignores there for current models. So Mission Control
  passes effort and permission mode as flags.
- **MCP servers are tested from inside** (`mcp-test.js`), over the container's own network, with the
  values its entry holds. They are taken out of any error before it leaves the container.
- **501:** webhooks, the setup page, pause, clone, hub skills, disabling an MCP server, deleting a
  session, and custom inference endpoints.

## How the pieces fit

```
┌─────────────────────────── one container ───────────────────────────┐
│  Spring Boot :8080                                                   │
│  ├── serves the Angular build (classpath:/static, SPA fallback)      │
│  ├── GET /config.js      runtime config from MC_* env (no rebuild)   │
│  ├── GET /health         liveness + docker connectivity              │
│  ├── /api/hosts          docker host registry (SQLite) + live probes │
│  ├── /api/containers     inventory / stats / logs / lifecycle        │
│  ├── /api/mcp-servers    MCP registry + Compose lifecycle             │
│  ├── /api/board/tasks    kanban state (SQLite)                       │
│  └── /ws/terminal        xterm.js ↔ docker exec (split shell panes)  │
│            │                                                         │
│            ▼ docker-java (zerodep transport)                         │
│  unix:///var/run/docker.sock  (mounted)  +  tcp://remote:2376 hosts  │
└──────────────────────────────────────────────────────────────────────┘
```

- The browser never talks to Docker — it physically can't (unix socket) and
  must not (daemon access is root-equivalent). The backend is the gateway.
- **Source of truth**: the Docker daemon and the Hermes containers themselves.
  The backend is read-through for all of that; nothing daemon-owned is cached
  or persisted.
- **SQLite** (file at `MC_DB_PATH`, volume `/data`) holds only dashboard-owned
  concepts that have no Hermes home: Docker hosts, MCP catalog definitions and
  agent links, profile templates, model providers, retained MCP volume metadata,
  schedules for a framework that has no scheduler, the audit log, ops board tasks, the prompt library, and the skill and guide libraries — a skill
  hermes cannot install by name has nowhere else to live, since there is no
  `hermes skills create`. Single-connection pool; no database server.

## MCP server catalog and Compose projects

The MCP Servers page is global rather than scoped to the active Hermes
container. Catalog entries are either a managed container, an external HTTP/SSE
endpoint, or a reusable stdio definition. Managed entries belong to one Docker
host and are rendered into a real Compose project named
`mission-control-mcp` on that daemon. The existing/user-owned project named
`mcp` is unrelated and is never adopted or modified.

Each host's generated Compose file lives below `/data/mcp-stacks`; SQLite is
the source of truth and the file can be regenerated. Compose mutations are
serialized per host and run without a shell; reads skip the lock. Managed services use the shared
`mission-control-mcp-net` network and stable service aliases. Same-host Hermes
containers are attached to that network when a catalog entry is connected;
cross-host connections require an explicit agent-reachable URL.

Reading a catalog record comes in two forms, and which one a call site uses matters.
`definition` answers from the SQLite row alone; `live` first re-reads the managed
service's runtime state, which costs a `docker compose ps` fork plus a container
listing, and persists what it finds. Only Compose mutations take the per-host
lock — reads do not, so a listing never waits out an image pull. Only a call about to act on whether the server
is up — connecting an Agent to it, an explicit check — takes `live`. The Agents page
enriches every profile with its catalog links on a 12-second poll and needs one
column, so that path takes `definition`.

Container configuration is allowlisted (image, list-form command, environment,
ports, support services and named volumes). Host binds, host networking,
privileged mode, devices, capabilities and Docker-socket mounts are rejected.
Secret environment/header values use the same encrypted-at-rest key as profile
templates and are passed to Compose at execution time rather than written into
the generated YAML. As with all container environment variables, their runtime
values remain visible to principals with Docker-daemon access.

## Frontend data loading

`window.__MC_CONFIG__` (served by the backend at `/config.js`, dev default in
`public/config.js`) carries `apiBaseUrl` and `dockerSocket`. There is one mode: the
store starts empty, health-checks the backend, then polls on periods staggered by how
fast each thing actually moves (`core/store/live-sync.ts`) — stats per running container
every 3s (network rates derived client-side from cumulative counters),
selected-container logs every 5s, containers every 10s, agents every 12s, scheduled jobs
every 30s, and published image tags every 300s. The two slow ones are deliberate: reading
a schedule is one `docker exec` per profile, and each image-tag lookup probes the daemon
for something that changes on the order of days. Log requests are non-overlapping and
container-scoped because Docker stdout/stderr has no reliable profile identity.

An unreachable backend shows an empty dashboard and a banner naming the address it
could not reach, and retries every 10s. That is deliberate: seeded demo inventory
used to fill the same screens, and an operator could not tell it from real state.

Hermes profile/agent introspection runs through bounded `docker exec` calls and
profile-file reads. SOUL, config, setup, skills, MCP, integrations and sessions are
all read from the container. Each agent Activity tab polls its own supervised
gateway log under `/opt/data/logs/gateways/{profile}` every five seconds; it does
not reuse the container-wide Docker stream.

### Scheduled jobs and inbound webhooks

Both are hermes' own features, driven the way profiles are: **reads come from the
files hermes owns, writes go through its CLI.**

- **Jobs** live in `<profile>/cron/jobs.json`. Listing reads that file rather than
  parsing the table `hermes cron list` prints; `hermes cron create/edit/pause/
  resume/run/remove` does the writing, because hermes parses the schedule
  expression, mints the job id and computes the next run. Only a `cron` schedule
  carries an expression — `once` stores a timestamp and `interval` a minute count —
  so the UI shows hermes' own display string, which is the one form every kind has.
  The page also reports when the gateway is down: hermes stores jobs either way,
  but nothing fires them.
- **Webhooks** live in `<profile>/webhook_subscriptions.json`, keyed by route name.
  A route needs the profile's `platforms.webhook` listener enabled first, which is
  a config write. Hermes generates each route's HMAC secret, so no secret ever
  travels through the dashboard to reach it.

Both are **per profile** while their pages are per container, so each listing fans
out over the container's profiles — one read each, capped like the other pollers —
and a profile that cannot be read loses only its own entries.

A route's HMAC secret is stored by hermes in plaintext and the sending provider
needs it, so the listing carries only a masked tail and revealing it in full is a
separate, deliberate request.

#### Where the framework has no scheduler

Claude Code can run a prompt and exit (`claude -p`), and that is all. Two things are added, each
where its state belongs:

- **A run is the container's** (`runs.js`). The exec that starts one leaves a supervisor process
  behind and returns; the record is a folder in the agent's own directory. So a run outlives the
  request, a restart of Mission Control, and nothing else: a container that stops takes its runs
  with it, and they read as interrupted.
- **A schedule is Mission Control's** (`schedules/`, SQLite). The image has no cron, its main process
  only sleeps, and a loop inside it would end with every update. A sequence also spans agents, which
  no single one of them could own. The engine saves a step's run id before it launches it, and the
  container launches an id once, which together make a restart at any point safe.

The jobs of one agent (`…/{name}/cron`) are the same routes for every framework: `RoutedCron` hands
them to the framework's own scheduler, or to `ScheduledCron` where there is none.

#### Host access is the operator's choice, never a guess

Mission Control never carries webhook traffic, and an agent container gets no port, mount or
environment variable the operator did not ask for. What it does offer are the two moments Docker
allows any of those to be set: **the deploy**, and **the recreate an image update already is**.
The same *host access* group sits on both forms and takes published ports, environment variables
and bind mounts, with presets for the Hermes features that need them — hermes' own dashboard
(9119, behind a generated basic-auth password), the API server (8642, with a generated key; also
what `hermes peer` talks to), a webhook listener (8644) and a repository mount. Every port binds
`127.0.0.1` unless the operator changes it, the same default `./mc` uses for the dashboard itself.
`HostAccess` holds the rules; `ContainerDeployer` applies them to the gateway container only, never
to the one-shots that seed the volume; `ContainerUpgrader` lays an update's over what the
container already has. On the update the tag the container already runs is a legitimate target
once access comes with it — the recreate is then the point — and the card's *host access* button
opens the dialog on exactly that, so publishing a port on an existing Agent is one dialog rather
than a hand-typed `docker run`. Nothing is ever removed this way: a row adds, or remaps a port the
container already publishes.

Two things a deploy always does, because they cost nothing and cannot be added later: it maps
`host.docker.internal` to the host gateway, which is how a Linux container reaches an inference
server on its host (Docker Desktop resolves the name on its own), and it gives `/dev/shm` the
1 GB hermes' Docker guide asks for, so the browser tool's Chromium does not crash. A writable
mount also widens `HERMES_WRITE_SAFE_ROOT` to cover it — the image confines hermes' file tools
to `/opt/data`, and a repository the agent cannot write to is the first thing an operator would
hit — unless the operator set that variable themselves.

Two mounts are refused with a 400 and the reason: the Docker socket, or a directory that carries
it, because an agent holding it has root-equivalent control of the host — the same rule the MCP
catalog applies — and anything shadowing `/opt/data` or `/opt/hermes`.

Why nothing is published *unless asked*, and never on demand:

- The webhook listener is **per profile**, and every profile defaults to port 8644. A container
  with three agents can have three listeners on three ports, and which ports those are is only
  decided when an operator enables them — long after the container was created. A deploy can
  only publish what the operator names.
- **Docker cannot add a port mapping to a running container.** Publishing on demand, at the
  moment a listener is enabled, would mean recreating the agent container and restarting the
  agent every time someone toggles a webhook.
- Host ports are **one namespace per host**. The daemon refuses a second container on a taken
  port, the deploy rolls back, and the operator picks another — Mission Control allocates
  nothing and records nothing.

Proxying inbound hooks through the dashboard was considered and rejected for a different
reason: an outside sender cannot hold the dashboard's access token, so a proxy route would have to
be an unauthenticated public trigger for agent runs. Note the asymmetry — hermes' own listener
verifies an HMAC signature per route, which is why exposing *it* is a reasonable thing to
ask an operator to do.

Three things follow, and are implemented:

- **The page claims reachability exactly when the daemon does.** `WebhookPlatformDto.published`
  is read from the container's port bindings (`PublishedPorts`), never remembered from a deploy —
  so a port an operator mapped by hand counts the same as one the form asked for. Until then the
  page shows the route URL with the listener's own port, not the `localhost` hermes prints, and
  says the route is unreachable.
- **Host access survives an image update, and an update can add to it.** The upgrade copies
  port bindings, exposed ports, `PublishAllPorts`, binds, environment and `--add-host` entries
  onto the replacement container, then lays the update's own rows over them — a port asked for
  again is remapped rather than bound twice, a variable replaces the line carrying its key, and a
  writable mount widens the write-safe root the container already had. Without the copy, moving
  an agent to a newer tag would silently un-expose its listener, with nothing on any page to say
  the hooks had stopped arriving.
- **The card links to hermes' own dashboard** once the daemon says 9119 is published, at the
  address a browser can reach: a remote daemon by its URL, the local socket by the name this
  page was reached by, and a loopback bind as bound — reachable from the docker host alone, which
  the link says. Behind Tailscale Serve the page's host is the sidecar, so host port 9119 on the
  local daemon is linked through Serve's own `:9119` route instead
  ([deployment-tailscale.md](deployment-tailscale.md)).
- **One listener port per container, not per profile.** Enabling a listener refuses a port
  another profile in the same container already holds, and walks a defaulted one up from
  8644 to the first free port. Profiles share one network namespace, so a second listener
  on 8644 never binds — and hermes reports that only in the gateway log of a profile
  nobody has open.

Two Hermes features stay out of reach even so. The Docker terminal backend — and the agent
running `docker build` or `docker run` itself — needs the daemon socket inside the agent
container, which is the one mount this dashboard refuses. And the OAuth logins that use a
loopback redirect need a browser to reach `127.0.0.1:<port>` *inside the container*: Spotify on
a fixed 43827, which a deploy can publish and an `ssh -L` from the operator's machine can reach,
and remote MCP servers with `auth: oauth`, which pick a port at login time and instead offer to
take the redirect URL pasted back. Nous Portal, OpenAI Codex, xAI, MiniMax and Anthropic use a
device-code flow — open the printed URL in any browser — so they work from the web terminal as
they are ([hermes' OAuth guide](https://hermes-agent.nousresearch.com/docs/guides/oauth-over-ssh)).

## Terminal

A VSCode-style panel pinned to the bottom of the dashboard
(`applications/mission-control-fe/src/app/shared/terminal-panel.ts`) bridges xterm.js to
the backend `/ws/terminal` endpoint, which runs `docker exec` (interactive tty, bash/sh)
inside a container — so `hermes` commands behave exactly as over `docker exec -it`. Binary
WebSocket frames carry raw terminal bytes; a text frame (`{"type":"resize",…}`) sets the size.

- **Tabs.** Each tab is an independent shell — its own xterm instance and its own WebSocket
  to a chosen host+container (`terminal-session.ts`) — so you can run two agents in the same
  container, or shells across different containers/hosts, at once. The backend treats every
  connection as a separate `docker exec` keyed by WebSocket session id, so N concurrent
  sessions need no server-side change.
- **Splits.** The panel body is a [dockview](https://dockview.dev) grid (`terminal-dock.ts`):
  `+` stacks a shell as another tab in the focused group, `◫` puts one *beside* it, and tabs
  drag between groups with the sashes resizing them against each other. Panes render `always`
  rather than only while visible, which is what keeps a hidden shell attached and streaming
  instead of torn out of the DOM. Floating and popped-out groups are disabled: xterm binds a
  terminal to the document it was opened in. The dock is a lazy chunk fetched on first open —
  the panel starts collapsed and shouldn't cost a layout engine before then. Every group is
  held above `220x80` px, so a twelve-way split cannot produce panes too small to hold a
  terminal.
- **Keyboard.** `Ctrl+Shift+←/→` moves the keyboard between panes, walking the tabs inside a
  group before stepping to the next one — a stack and a row read as one ring. The session
  *declines* the chord (`isPaneChord`, returned as `false` from xterm's custom key handler) so
  it reaches the dock's single capture-phase listener instead of every open terminal's PTY.
  Tabs are `role="tab"` on a `role="tablist"` strip with `aria-selected` and a roving
  tabindex, so the whole strip is one Tab stop and `Enter`/`Space` activates a pane.
- **Fits.** Only a pane that is on screen fits and reports its grid, and a fit lands 120ms
  after the layout stops moving (`fitLater`). Every fit is a SIGWINCH the far end answers by
  redrawing its prompt, and a sash drag reports a new size per pointer frame with no
  drag-ended event to hang one fit off — unbounded, that is the prompt stamped across the
  input line. The panel-height drag brackets its own fits explicitly on top of that.
- **The column floor.** Growing a terminal is harmless; *shrinking* one rewraps every
  hard-wrapped line it already holds, and output printed once and never redrawn cannot
  survive that — hermes draws a full-width bordered banner at startup and does not repaint
  on `SIGWINCH`, so a rule printed at 236 columns rewrapped at 118 puts its right-hand text
  across the seam. Any terminal does this; drag a window narrower after running `hermes` to
  see the same wreckage. So the grid a pane has *printed at* is a floor it never goes below:
  a narrower box scrolls sideways to it (xterm's viewport declares `overflow-y: scroll`,
  which resolves `overflow-x` to `auto`) instead of reflowing. The floor is raised by output
  arriving, not by any box the pane once had, and it lifts when the buffer is empty again —
  which is what makes `⌫` and `↻` the way back to a pane fitting its box. Deliberately with no
  expiry: while the floor binds it is holding the grid wide, so everything printed since was
  drawn wide too, and dropping it after some number of rows would rewrap a buffer that is
  *entirely* wide content — one mangled banner traded for a shredded history. A pane being held
  wide says so, since intact-but-offscreen output otherwise reads as truncated — as chrome
  along the pane's bottom edge (`terminal-notice-view.ts`) carrying the `refit` that clears it,
  not as text written into the buffer. It *was* written into the buffer, which put it where the
  operator was looking at the cost of putting it into the scrollback they copy, into a stream
  tools parse, and across whatever line the shell was mid-way through drawing.
- **Targets.** A new tab defaults to the active container but is re-pointable to any container
  via a per-tab picker. The tab list (host+container per tab) *and the arrangement* persist to
  `localStorage` (`mc-terminal-tabs`, envelope `v: 2`; a `v: 1` payload restores its tabs into
  one group) and are restored on reload; the exec sessions themselves always restart on
  reconnect, since a shell is bound to its connection. A saved arrangement is pruned to the
  tabs that actually came back before it is loaded (`pruneLayout`) — an unconfigured tab is
  never saved, so its pane has to go with it and the split it was half of collapses. Two things
  `pruneLayout` leans on are dockview's private business, not its API: the serialized layout's
  shape, and the `dist/dockview-core.js` path the styled bundle lives at. Neither fails at
  compile time if a release moves it, so the dependency is pinned (`~8.2.0`) and a spec puts a
  real `toJSON()` back through the prune into a fresh dock — a shape change fails that instead
  of silently costing the saved arrangement.
- **Agent shortcut.** `shell →` on an agent card (`/agents`) opens a tab pinned to that agent's
  container and types `hermes -p <profile>` into it, so one click lands in a session with that
  agent. `HermesStore.openTerminal()` carries the target; the command is sent as ordinary stdin
  once the first output frame proves the exec is wired (the WebSocket opens before the backend
  registers the shell, so anything sent on `open` would be dropped). Clicking the same agent
  again focuses the tab it already made; re-pointing that tab at another container clears the
  command, so `hermes -p <profile>` never runs where the profile does not exist.
- **The end of a shell.** The daemon has no call that ends an exec, and a shell outlives its
  socket when a program is in front of it or Mission Control is killed. So `OpenedShells` gives each
  a mark in its environment and a row in `terminal_shells` before it starts, and ends it from inside
  the container: the process with that mark whose parent is outside it, and no other. It does so
  when the socket closes, at shutdown for up to five seconds, and in every sweep for rows that no
  terminal of this process is attached to.
- **Exec user.** The shell runs as `mc.terminal.user` (`MC_TERMINAL_USER`, default `hermes`) —
  the same user every profile-scoped exec uses, because a root shell writing into `/opt/data`
  leaves files the agent itself can no longer read. An image without that account sets the
  variable empty, which keeps the image default.
- **Command drawer.** The `cmds` button opens the hermes CLI reference inside the panel.
  Its lines carry the focused pane's profile, and **insert** types one at the prompt *without* a
  newline — the operator still presses Enter. The same list is a full page at `/reference`,
  which sends its lines through the existing terminal request channel.

## Environment variables (combined image)

| Var | Default | Meaning |
|---|---|---|
| `MC_DOCKER_SOCKET` | `unix:///var/run/docker.sock` | local daemon endpoint |
| `MC_CONTAINER_FILTER` | `hermes` | substring marking Hermes-related containers (`?all=true` bypasses) |
| `MC_HERMES_IMAGE` | `nousresearch/hermes-agent` | image a Hermes deploy uses; blank takes Hermes out of the fleet match |
| `MC_OPENCLAW_IMAGE` | `openclaw/openclaw` | image an OpenClaw deploy uses. Published tags are looked up on Docker Hub only |
| `MC_CLAUDE_CODE_IMAGE` | `localhost/claude-code` | image a Claude Code deploy uses, and the name `./mc build claude-code` tags. Set a registry name for remote Docker hosts |
| `MC_DEFAULT_FRAMEWORK` | `hermes` | framework of a deploy that names none, and of a container carrying neither an `mc.framework` label nor a known image |
| `MC_REGISTRY_TAGS` | `true` | look up published tags on Docker Hub; set `false` for air-gapped installs (tag listing then shows only pulled images) |
| `MC_DB_PATH` | `/data/mission-control.db` | SQLite file |
| `MC_MCP_STACK_DIR` | `/data/mcp-stacks` in the image | generated non-secret per-host Compose files |
| `MC_API_BASE_URL` | `` (same origin) | only for split FE/BE deployments |
| `MC_PORT` | `8080` | server port |
| `MC_TERMINAL_USER` | unset | container user the web terminal's shell runs as; unset takes the framework's own (`hermes`, `node`) |
| `MC_TERMINAL_IDLE_TIMEOUT` | `30m` | how long a terminal that nobody types in, no output reaches and no dashboard shows stays open |
| `MC_SECRET_KEY` | required | AES key for encrypted template secrets; `./mc` creates and reuses it automatically |
| `MC_SECRET_KEY_PREVIOUS` | empty | prior key accepted temporarily during rotation |
| `MC_AUTH_TOKEN` | required | the access token every API call and terminal must present, 32+ characters of `A-Za-z0-9_-`; `./mc` creates it, `./mc token` prints it |
| `MC_MCP_MODE` | `full` | what `POST /mcp` lets an agent do: `full`, `read` (GET only) or `off` (404). Unknown value fails startup |
| `MC_MCP_EXEC` | `false` | whether an agent on `POST /mcp` may also run commands, change files, use saved credentials and widen another agent's permissions. The dashboard may either way |
| `MC_CORS_ORIGINS` | the `ng serve` origins | where the dashboard is served from. Origins allowed to write, and (with loopback) the only `Host` names answered |
| `MC_LOG_LEVEL` | `INFO` | level for `missioncontrol` only; `DEBUG` adds per-operation detail without turning on the libraries' own logging |

### Logging

The console pattern is `timestamp LEVEL SimpleClassName : message`. The PID, the application
name and the fully-qualified logger are dropped — one process per container makes all three
constant — and Spring's banner, its startup-info lines and the boot chatter from Tomcat,
Hikari and the servlet context are switched off. `StartupSummary` replaces them with one
block naming the port, the Docker endpoint and whether it answered, the database file, the
MCP stack directory, and whether secrets use a real key or the dev one.

What each level means here:

- **ERROR** — a defect or a state the operator must repair: an unhandled request failure, an
  MCP Compose operation that failed on its own executor (where no request ever sees it), an
  upgrade that could not remove its replacement.
- **WARN** — degraded but handled, and anything destructive: removing a container and its
  data volume, deleting an MCP server whose volumes are retained, a rolled-back deploy, an
  unreachable daemon, a container hidden from the fleet view.
- **INFO** — one line per real state change: deploy, upgrade, start, stop, host added or
  removed, MCP provisioned/started/stopped, startup summary.
- **DEBUG** — per-operation detail that is normally uninteresting: terminal teardown and
  sweeps, best-effort refreshes, a terminal opened on a stopped container.

Conditions that hold across polls are reported once, not once per poll — the fleet view
refreshes every 10 seconds, and its exclusion warnings previously accounted for 93% of all
log output.

### Container deploy defaults

Mission Control deploys Hermes containers with:
- `gateway run` as the command
- a per-container volume mounted at `/opt/data`
- restart policy `unless-stopped`
- a 1 GB `/dev/shm` — what the vendor's Docker guide asks for, so the browser tool's Chromium
  does not crash under Docker's 64 MB default
- `host.docker.internal` mapped to the host gateway, so a local inference server is reachable on
  Linux daemons too
- published ports, environment variables and bind mounts **only when the deploy asked for them**
  (`HostAccess`, above) — nothing otherwise
- bounded readiness checks followed by creation of requested named profiles

The current Hermes image initializes the default profile on first boot. Mission
Control waits for that initialization and rolls the container and volume back
if readiness or named-profile creation fails. Permanent removal deletes only
the recorded Mission Control-managed volume; external mounts are never guessed
or deleted.

### Container image updates

Docker cannot swap the image of a running container, so moving an Agent onto a
newer tag means replacing the container. Mission Control does that without
touching the Agent's data:

- The target tag is **pulled first**, before anything is stopped, so a bad tag
  or an unreachable registry costs no downtime.
- The old container is **renamed aside**, not removed. The replacement is created
  under the original name with the same labels, binds, restart policy, command,
  user-defined networks, published ports, resource ceilings and `/dev/shm` size — notably the managed MCP network, which
  is attached after deploy and would otherwise be silently lost, and any port an
  operator mapped by hand to reach a webhook listener. Only once the replacement
  passes readiness is the parked original removed; any failure restores it.
- The `mc-hermes-<name>` volume is **reattached, never recreated or deleted**, so
  profiles, souls, memory, skills, sessions and credentials carry over. No
  bootstrap one-shots run — the profiles already exist, and the `mc.profiles`
  label records only what the original deploy seeded, not what exists now.
- **Host access asked for on the update is laid over the copied set** — new ports, variables
  and mounts, a remapped port replacing its old binding — and the tag the container already
  runs is accepted as the target when access comes with it. That is how a port is published on
  an Agent deployed without one; an update onto the same image with nothing asked is still
  refused as a 409, since recreating for no reason drops every Agent's session.
- A container that was **stopped stays stopped**; an operator parked it on purpose.
- Recreating mints a new container id, so `board_tasks` and `mcp_agent_links`
  rows are repointed at it in one transaction. A failed remap is logged but does
  not undo a healthy update.
- Containers left behind by an interrupted update keep a `-mc-upgrade-<hex>`
  suffix. They are hidden from the fleet listing and reachable via `?all=true`.

Host-config customizations applied out of band (`docker update`, CPU or memory
limits) are outside the copied set and are not preserved. Port mappings are inside
it, because a mapping cannot be re-applied to a running container and is the only
way a webhook listener is reachable.

## Security notes

- Mounting `docker.sock` gives the container root-equivalent control of the
  host. For production, front the socket with a restricted proxy (e.g.
  docker-socket-proxy allowing only the endpoints used here).
- **Every controller and the terminal socket require `MC_AUTH_TOKEN`** (`web/AccessToken`), and
  the server does not start without one. Network position is not enough: agents run on the same
  daemon, and on Docker Desktop a container reaches a port published on the host's loopback
  through `host.docker.internal`. The check is on the handler rather than the path, so a new
  controller is closed by default; only `/health`, `/config.js` and the static shell are open.
  It is one shared secret: it says *someone with the token*, never who. To rotate it, replace the
  value in `.mission-control.env` and `./mc start`; every browser signs in again.
- The browser sends it as a bearer header from `localStorage`, not a cookie: a cookie for
  `localhost` is also sent to every other port there, agent-published ones included. The terminal
  carries it as a WebSocket subprotocol, since a browser cannot set a header on a socket.
- **A request for a `Host` the dashboard is not served under is a 403** (`web/HostGuard`), which
  is what stops DNS rebinding. The names come from `MC_CORS_ORIGINS`, plus loopback.
- **`POST /mcp` hands an agent the whole API** through two tools (`mcpendpoint/`, [api.md](api.md#mcp-endpoint--the-api-as-two-tools-for-agents)).
  It reuses `MC_AUTH_TOKEN` and calls back into the server over loopback, so each route's own
  checks run. Whoever holds the token already owns the Docker host — deploy, mounts and the
  terminal are all behind it — and MCP changes nothing about that. `MC_MCP_MODE=read` limits the
  tool to `GET` — a guard rail for a cooperative agent, not a boundary, since the agent still
  holds the token and can call the REST API directly; `off` unmounts the route (404). The webhook secret route is refused in every mode.
- **Running commands and changing files is off over MCP** until `MC_MCP_EXEC=true`
  (`audit/McpExecSwitch`). An agent acts on text it reads, output of other agents included, and
  these routes turn a sentence in that text into a command. So do a skill and a stdio MCP server once
  the agent that gets them can be run, and a saved credential goes wherever its server's url says:
  `agents/RoutedProfiles` and `AgentMcpController` ask the same switch. Off, those ways are closed;
  another is not, since deploying a container also runs code. Every run, command and file change is
  kept in the audit log (`audit/`, `GET /api/audit`), without arguments or contents.
- `POST …/exec` and the file routes need a container that is positively an agent's: the framework
  fallback that serves a page would have let them into a database on the same host.
- `HostGuard` applies to `/mcp` like any route: `Host` must be loopback or named in
  `MC_CORS_ORIGINS`. An agent in a container reaching Mission Control as
  `host.docker.internal:8080` needs that name (with the port) listed, or it gets a 403.
- Remote hosts are plain `tcp://`; TLS daemon sockets are not implemented yet.
- Managed MCP lifecycle uses the Docker CLI Compose plugin inside the Mission
  Control image. Only the `mission-control-mcp` project is owned; project-label
  collisions fail closed instead of deleting unknown containers.
- Destructive UI actions (remove container/host) require typed confirmation,
  and the backend refuses to delete the local socket host.
- Plain `./mc start --ts=off` binds to `127.0.0.1`; setting `BIND_ADDRESS`
  explicitly can expose the dashboard, and the token with it since there is no TLS, and prints a
  warning.
- Agent containers publish no ports unless a deploy or an update asked. Every published port binds
  `127.0.0.1` unless the operator changes it, and the Docker socket cannot be mounted into
  an agent. A webhook listener authenticates separately — hermes verifies an HMAC signature per
  route. The dashboard and API-server
  presets generate a password and a key; like every container environment variable, both
  are visible to anyone with daemon access.

## Development

```bash
# backend (terminal 1) — http://localhost:8080
mvn -q install -DskipTests -Djacoco.skip=true   # once, and after a change under libs/
cd applications/mission-control-server && MC_ALLOW_DEV_KEY=true mvn spring-boot:run

# frontend (terminal 2) — http://localhost:4300, proxies /api + /health to :8080
cd applications/mission-control-fe && npm start
```

`public/config.js` points the dev frontend at the backend; the combined image
serves the same file from `MC_*` environment variables instead.

Backend tests follow the seams and conventions in [testing.md](testing.md) — most of the code
worth testing here sits behind a Docker daemon, a provider API or an async executor, and that
document is how it is reached without one.
