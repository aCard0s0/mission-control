---
type: process
status: verified
verified: main @ 7d99214 · 2026-09-03
consumes: [container, profile, mcp-server-entry, board-task, prompt, image]
produces: []
---

# hydrate-poll

The frontend's clock. Probe the backend, load what more than one page needs once it answers,
then keep each domain fresh on its own period. `LiveSync` — `core/store/live-sync.ts:41`.

## Input → Movement → Output

Nothing goes in but `window.__MC_CONFIG__`. The store starts **empty**, health-checks the
backend, loads each domain once, then re-reads each on a staggered timer. Out come signals the
pages render from.

## Why this shape

**There is one mode, and it is "talk to the real backend".** An unreachable backend shows an
empty dashboard and a banner naming the address it could not reach, retrying every 10 s
(`RETRY_MS`, `core/store/live-sync.ts:36`). That is deliberate and the architecture doc says why:
seeded demo inventory used to fill the same screens, and **an operator could not tell it from
real state**.

**The periods are staggered on purpose** (`core/store/live-sync.ts:22`): container state moves
fastest, published image tags change on the order of days and each lookup probes the daemon.

| Domain | Period | Why |
|---|---|---|
| stats | 3 s | per running container; network rates derived client-side from cumulative counters |
| logs | 5 s | selected container only, non-overlapping requests |
| containers | 10 s | the fleet |
| agents | 12 s | per profile; enriched with catalog links — the path that forced [`definition` vs `live`](../objects/mcp/mcp-server-entry.md) |
| jobs | 30 s | a schedule changes when a job runs or an operator edits one, and reading it is **one exec per profile** |
| imageCatalogs | 300 s | each lookup probes the daemon; tags change over days |
| health | 10 s | the probe again — the domain polls keep their last state quietly on failure, so this is the only path that can raise the banner after the first connect (`core/store/live-sync.ts` `checkHealth`) |

Log requests are **non-overlapping and container-scoped**, because Docker stdout/stderr has no
reliable profile identity. Each agent's Activity tab polls its *own* supervised gateway log under
`/opt/data/logs/gateways/{profile}` every five seconds — it does **not** reuse the container-wide
Docker stream.

**Conditions that hold across polls are reported once, not once per poll.** The fleet view
refreshes every 10 s and its exclusion warnings previously accounted for **93% of all log
output**.

## Steps

1. Read `window.__MC_CONFIG__` — served by the backend at `/config.js`, dev default in
   `public/config.js`. Carries `apiBaseUrl` and `dockerSocket`.
2. `probeBackend()`; on failure set the banner and retry in `RETRY_MS`
   (`core/store/live-sync.ts:85`).
3. Load through its store every domain something other than one page reads
   (`core/store/live-sync.ts:89`). A domain whose only reader is its own page — prompts,
   guides, webhooks, and the three group families — is **not** loaded here: that page loads it
   on entry, and doing both meant a deep link fetched it twice at once. Webhooks were also
   *polled* here once, one exec-backed request per profile every 30 s with the page closed;
   the page owns that poll now (`pages/webhooks.ts`), gated on visibility like everything here.
4. Start one timer per domain from `POLL` (`core/store/live-sync.ts:22`).

## If you change this

- **Hits:** every store in `core/store/` (they are the poll targets); the banner in
  `store-context.ts`; backend read paths — **adding a poll is adding load to a specific
  endpoint**, and if that endpoint refreshes MCP runtime state it also contends for the
  [per-host Compose lock](mcp-apply.md).
- **Does not hit:** the terminal. Its WebSockets are outside this clock entirely — see
  [terminal session](../objects/dashboard/terminal-session.md).

## Surfaces

| Surface | Role |
|---|---|
| `/config.js` | the only bootstrap input |
| `/health` | the probe |
| every `/api/**` read route | polled |

## See

- Source: `applications/mission-control-fe/src/app/core/store/live-sync.ts`
- `docs/architecture.md`, "Frontend data loading"
