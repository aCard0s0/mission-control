---
type: object
cluster: agents
universe: dashboard
status: verified
verified: claude/mission-control-mcp-gaps-14ae87 @ e4947ee · 2026-12-24
entity: applications/mission-control-server/src/main/java/missioncontrol/schedules/ScheduleEngine.java
---

# Schedule

Agents run on time, one after the other, by Mission Control. Tables `schedules` and
`schedule_events`, served at **`/api/schedules`**.

## Why this shape

**It is here because the framework has no home for it.** Claude Code has no scheduler, and a loop
inside the container would end with every update of it. Hermes has one, and keeps its own: see
[cron job](cron-job.md).

**A sequence spans agents**, so it belongs to a container and not to a profile. A schedule of one
step is a profile's job all the same, and `ScheduledCron` shows it as one
(`schedules/ScheduledCron.java:19`).

**Written before it is acted on.** The run id of a step is saved, then launched
(`schedules/ScheduleEngine.java:258`), and the container launches an id once. A restart at any
point picks up the cycle in the `cycle` column and starts nothing twice.

**Nothing is made up for.** A due time that finds the cycle before still running, or that passed
while the server was down, is counted as skipped.

## Shape

- States: `active` · `paused` · `stopping` · `ended`; ends by `repeat`, `until`, `stopped` or
  `container_gone`
- Timing: `every Nm|Nh|Nd` or five-field cron (`schedules/Timing.java:16`)
- A tick every 5 s (`mc.schedule-tick`), one thread per schedule with something to do, one lock per
  schedule

## Connected to

- **owns:** its events; they are part of the agents' logs
- **owned-by:** a [container](../docker/container.md), by id. **A `ContainerIdListener`**: repointed when
  an update replaces it (`schedules/ScheduleRepository.java:117`)
- **joins:** [headless runs](headless-run.md), which it starts; the shared folder, for a step's condition
- **looks-like-but-is-not:** a Hermes [cron job](cron-job.md), which Hermes fires

## If you change this

- **Hits:** `schema.sql` (a new column also needs `SchemaUpgrades`), `ScheduledCron` and so the Jobs
  tab, `AgentLifecycle` (an agent of a live schedule is not deleted), the frontend's schedule store,
  `docs/api.md`
- **Does not hit:** `HermesCron`

## Surfaces

| Surface | Role |
|---|---|
| `/api/schedules` | all of it |
| `…/{name}/cron` of an agent whose framework keeps no jobs | those of one step |

## See

- Source: `schedules/`
- Contract: [../../../api.md](../../../api.md)
