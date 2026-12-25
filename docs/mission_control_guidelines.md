# Hermes Mission Control — Product & Design Guidelines

> A lightweight operations dashboard for [Hermes Agent](https://hermes-agent.nousresearch.com/) deployments.
> Read and visualize almost everything. Edit only the smallest safe config surface.

---

## 1. Product Direction

Mission Control is a thin visualization and configuration layer on top of existing Hermes Agent capabilities. It is **not** a new agent runtime, scheduler, memory engine, chat engine, or orchestration platform — Hermes already provides all of those.

> **Amended for frameworks that lack one of them.** The rule is not to build a second one, so it
> holds only where there is a first. Claude Code has no scheduler, so Mission Control runs its
> agents on time itself ([schedules](api.md#schedules--run-agents-on-time-one-after-the-other)): when, in
> which order, and when it ends. It does not decide what an agent does, pass anything between
> agents, or retry. Hermes keeps its own jobs, and Mission Control fires none of them.

The dashboard exists to answer three questions fast:

1. **What is deployed?** — Which Hermes containers are running, and which profiles/agents live inside each one.
2. **What is each agent connected to and doing?** — Gateways, MCP servers, skills, scheduled jobs, recent sessions and logs.
3. **What small thing do I need to change?** — Deploy/remove a container, add/remove a profile, edit a system prompt (`SOUL.md`), toggle a skill or MCP server, manage a cron job or webhook.

### Hermes concepts the dashboard maps to

Mission Control mirrors real Hermes Agent structures rather than inventing its own:

| Dashboard concept | Hermes reality |
|---|---|
| Container | A Docker deployment of Hermes (CLI + gateway modes, volume-mounted config). Sandbox backends: local, Docker, SSH, Singularity, Modal. |
| Agent / Profile | A Hermes profile — an isolated home directory (`~/.hermes/profiles/<name>/`) with its own `config.yaml`, `.env`, `SOUL.md`, memory, sessions, skills, state DB, cron jobs, gateway state, and logs. |
| System prompt / Soul | `SOUL.md` — personality directives and instructions. |
| Active config | `config.yaml` — model selection, provider settings, toolsets, `terminal.cwd`. |
| Integrations | Per-profile gateway processes: Telegram, Discord, Slack, WhatsApp, Signal, Email, and other platforms. Each gateway has its own bot token; token conflicts across profiles are surfaced. |
| Skills | Open-standard skills (agentskills.io compatible), bundled + user + Skills Hub. |
| MCP | MCP servers connected per profile, with tool filtering. |
| Jobs | Hermes built-in cron scheduler — supports 5-field cron (`0 9 * * *`), natural phrases (`every monday 9am`), durations (`30m`), and ISO timestamps, with delivery to any platform. |
| Sessions / Subagents | Conversation sessions and isolated parallel subagents. |

### Two supported deployment styles

1. **Multiple Hermes containers** — one profile each, or
2. **One container, multiple profiles/agents** inside it.

The dashboard treats both uniformly: select a container → see its profiles.

---

## 2. Pages

1. **Overview** — system health cards for the selected container.
2. **Containers** — detect, deploy, stop, and remove Hermes containers; create them pre-seeded with one or more profiles.
3. **Agents** — profile cards (active / idle / dormant), statistics, and a detail view per agent:
   - Active config summary (model, provider, toolsets)
   - `SOUL.md` and other key files (`MEMORY.md`, context files) — view always, edit only the approved surface
   - Enabled skills (add / remove)
   - MCP servers (add / remove, connection state)
   - Messaging integrations and connectivity checks (Slack, WhatsApp, Discord, Telegram, Signal, Email)
   - Scheduled jobs owned by the agent
   - Recent sessions and minimal logs
4. **Prompts** — a library of reusable prompt text (category, notes, tags), readable compact or expanded, copied out to wherever it is needed.
5. **Ops Board** — Kanban-style execution view of agent tasks (queued / running / review / done).
6. **Calendar** — scheduled cron jobs across the container; create, pause, edit prompt, reassign to another agent.
7. **Webhooks** — manage inbound webhooks per agent (URL, secret, event filters, recent deliveries).
8. **CLI Reference** — the hermes command surface, searchable and scoped to a chosen profile, with each line insertable into the web terminal. Reading only: the dashboard never runs one of these on its own.

---

## 3. User Flows

### Flow A — Select Container

1. User opens Mission Control and lands on a container rail/selector with all detected Hermes containers, plus a "deploy new" action.
2. Selecting a container makes it the **active context** for every page.
3. All data shown afterwards belongs to that container only.

Container selector shows: name, short ID hash, status (`running / stopped / unhealthy / unknown`), image + version, uptime, profile count, and a resource usage summary.

**Hard rule:** the dashboard never mixes data from multiple containers in one view. Switching containers is always explicit.

### Flow B — Container Overview

Cards on the overview page:

- CPU, RAM, disk, network I/O (live sparklines)
- Container uptime and health
- Active / idle / dormant profiles
- Recent errors and minimal log tail
- Jobs enabled + last run
- MCP servers connected
- Communication integrations detected (Slack, WhatsApp, Discord, Telegram, Signal, Email…)

### Flow C — Inspect / Create Agent

1. User picks an agent card (or "new agent").
2. Detail view answers: *what is this agent connected to, what can it do, what has it been doing recently?*
3. Creating an agent asks only for: name, model provider + model, API key, optional clone source (mirrors `hermes profile create --clone`).
4. Edits allowed: any **whole document whose shape the dashboard owns** — `SOUL.md`,
   `MEMORY.md`, `config.yaml`, `.env` entries, a skill's files — plus toggles (skill/MCP
   enable, job enable/pause) and lifecycle (create/delete a profile, install/remove a skill,
   add/remove a cron job or webhook). Read-only stays anything hermes mints or parses for
   itself: job ids, schedule expressions, HMAC secrets, session history, the bundled
   manifest — which is why every write of those goes through the `hermes` CLI rather than
   through a file. Deep links to native Hermes tooling stay beside all of them.

   This replaces an earlier enumeration (`SOUL.md`, display metadata, toggles, job
   enable/pause) that the code had already outgrown: `PUT …/skills/{name}/content`,
   `PUT …/config`, `PUT …/env` and the cron and webhook routes all write more than it
   allowed. A rule ages better than a list.

   A skill deployed from the library writes into `<profileDir>/skills/<name>/` and nowhere
   else: every relative path is validated segment by segment against the profile-name rule
   before it is concatenated, and nothing is written if any path in the set is rejected.

---

## 4. MVP Definition

The MVP is successful when a user can:

1. Select a Hermes container.
2. See real container resource usage.
3. See the profiles/agents inside the selected container.
4. See active agents and minimal logs.
5. Inspect active config and integrations for one agent.
6. View agent work on a Kanban-style ops board.
7. Safely edit only the system prompt / `SOUL.md` and small approved config fields.
8. Jump to existing Hermes features instead of replacing them.

---

## 5. Visual & Interaction Design

Deliberately **not** the Hermes website aesthetic. Mission Control has its own identity: a flight-operations room, calm and precise.

### Direction — "Night Ops"

- **Theme:** deep near-black canvas with a single high-voltage accent (signal green) plus a small semantic palette (amber = warning, red = critical, cyan = info). Light is information: anything glowing is live data.
- **Typography:** a characterful grotesque for display headings, a clean grotesque for UI text, and a monospace for telemetry (IDs, logs, metrics). Tabular numerals everywhere data ticks.
- **Surfaces:** flat panels separated by hairline borders rather than drop shadows; subtle grain/scanline texture allowed at very low opacity. Corners barely rounded.
- **Data first:** sparklines, gauges, and status dots over decorative illustration. Every metric ticks live; numbers animate when they change.
- **Motion (GSAP):** purposeful and physical — staggered panel entrances on route change, counters that roll, status transitions that pulse once then settle. Nothing loops endlessly except genuine live indicators. Respect `prefers-reduced-motion`.
- **Density:** operator-grade. Compact rows, generous information per screen, but a strict 8-pt rhythm so it never reads as clutter.
- **Voice:** terse system language — "3 agents active · 1 dormant", "gateway up 14d".

### Component conventions

- Status is always shown as dot + word, never color alone (accessibility).
- Destructive actions go through the one confirmation dialog (`shared/confirm.ts`), never the
  browser's `confirm()`. Deleting a container, a profile or an MCP server requires typing its
  name; a dashboard-owned record (prompt, credential, blueprint, skill, guide, group) asks
  without the typed phrase. The row action is always labelled **delete**; **remove** is only
  for taking a row out of a form (a variable, a header, a file).
- Read-only fields visibly locked, with a hint pointing to the native Hermes CLI command.
- Empty states teach: a `.panel.empty` with the `hermes …` command that would populate the
  view as a `.lock-hint` line. Never bare text.
- Every page opens with the global `.page-head` (`src/styles.scss`): a scope crumb over the
  page name, `.head-stats` right-aligned, then the page's one primary action. The crumb
  vocabulary is fixed — `FLEET` (daemon-wide: Containers, Models), `GLOBAL LIBRARY` (what the
  dashboard owns: Blueprints, Credentials, MCP Servers, Prompts, Skills), the container's name
  (container-scoped: Overview, Agents, Ops Board, Calendar, Webhooks), `DASHBOARD` (CLI
  Reference, Server Logs). On a library page the `+ new` sits at the right of the filter bar;
  a page with no filter bar puts it in the header.

---

## 6. Architecture Notes (frontend)

- Angular (standalone components, signals, OnPush/zoneless), SCSS design tokens.
- GSAP for entrance/transition animation; CSS for micro-states.
- A mock Hermes API layer (signal stores + simulated telemetry streams) stands in for the real container/agent endpoints, kept behind an interface so a real adapter can replace it without touching UI.
- All pages scoped to a `selectedContainer` signal — enforcing the no-mixing rule at the store level, not per page.
