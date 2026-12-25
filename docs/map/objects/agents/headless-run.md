---
type: object
cluster: agents
universe: live
status: verified
verified: claude/mission-control-mcp-gaps-14ae87 @ e4947ee · 2026-12-24
entity: libs/agent-framework-claude-code/src/main/resources/missioncontrol/framework/claudecode/runs.js
---

# Headless run

One prompt an agent works on without a terminal: `claude -p`. Served at
**`/api/agents/{hostId}/{containerId}/{name}/runs`** through the `AgentRuns` surface
(`framework/AgentRuns.java:16`). Claude Code only; the `RUNS` capability says so.

## Why this shape

**The container owns the run, not a connection.** An exec ends with whoever holds it, and a run
takes minutes. So the exec that starts one only writes a folder and spawns a supervisor process of
its own, which waits for the agent's turn, runs `claude-agent`, and writes down the end. Neither
the caller nor Mission Control has to be there for that.

**Nothing about it is in SQLite.** `runs.js` reads the folders; a run whose supervisor is gone
is read as `interrupted`, which is how a container restart shows.

**An id is launched once.** The server mints it and may ask twice. That is what a
[schedule](schedule.md) leans on when a restart falls between its save and its launch.

## Shape

- Folder: `/data/profiles/<name>/.mission-control/runs/<id>/` — `run.json`, `prompt`, `stdout`,
  `stderr`, `supervisor`, `cancel`
- States: `queued` · `running` · `ok` · `error` · `timed_out` · `cancelled` (`agents/api/RunDto.java:37`)
- Runs of one agent take turns; `createdAt` is their order, and unique
- What it may do: the agent's `settings.json`, read at start and passed as flags. `effortLevel` there
  is ignored by Claude Code for current models, and a mode that skips all rules is not taken over

## Connected to

- **owns:** nothing
- **owned-by:** a [profile](profile.md); deleting one with a run in flight is a 409
  (`agents/AgentLifecycle.java:92`)
- **joins:** the agent's sessions, through `sessionId`; the agent's log (`runs.js`, `logs`)
- **looks-like-but-is-not:** an exec (`POST …/exec`), which is a command, ends with its caller's
  timeout and leaves no record in the container

## If you change this

- **Hits:** `runs.js` and `common.js` (which `files.js` shares), `ClaudeCodeRuns`, the fake `claude`
  in the library's test resources, `RunDto`, `schedules/`, the frontend's runs panel, `docs/api.md`
- **Does not hit:** Hermes and OpenClaw, which answer 501

## Surfaces

| Surface | Role |
|---|---|
| `…/{name}/runs`, `…/{name}/run-settings` | start, read, cancel; what runs may do |
| [schedules](schedule.md) | starts them on time |

## See

- Source: `framework/claudecode/ClaudeCodeRuns.java`
- Contract: [../../../api.md](../../../api.md)
