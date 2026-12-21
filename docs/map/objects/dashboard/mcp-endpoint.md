---
type: object
cluster: dashboard
universe: live
status: stub
entity: applications/mission-control-server/src/main/java/io/hermes/missioncontrol/mcpendpoint/McpEndpointController.java
---

# MCP endpoint

Mission Control itself served over MCP at `POST /mcp`, package `mcpendpoint/` — **not** the
[MCP server catalog](../mcp/CONTEXT.md) in `mcp/`, which is the servers agents connect *to*.

Stub: written from the approved plan before the code merged, so it carries no `path:line`
citations and no `verified:` stamp. Re-read it against the classes and promote it.

## Why this shape

The API is ~150 routes; the endpoint exposes it as **two tools** (`api_reference`, `api_call`)
rather than one per route, so there is no second copy to drift and every validation rule is the
controller's own. `ApiGateway` calls back into the same server over loopback with the caller's
`Authorization` header, which is also why it needs no auth of its own.

It is a plain `@RestController` rather than a framework transport because `AccessToken` guards by
handler type: a `RouterFunction` route would bypass it. Stateless by construction — JSON
responses, no SSE, no session id.

## Shape

- `McpEndpointController` — `POST /mcp`, JSON-RPC parsing and the five methods
- `ApiGateway` — `api_call`: path guard (`/api/` only), method allowlist, mode, secret-route deny, 100,000-character cap; marks its loopback request with `X-MC-Via-Mcp`
- `agents/api/OmittedOverMcp` — writes a profile's `configYaml` as `null` on a request carrying that header
- `ApiReference` — `api_reference`: the live route list, plus sections of `docs/api.md` bundled into the jar at `classpath:/mcp/api.md`
- `McpMode` — `off | read | full` from `MC_MCP_MODE`, default `full`; `off` leaves the controller unregistered (404)

## Connected to

- **owns:** the JSON-RPC surface and the two tools; nothing in SQLite
- **owned-by:** nothing; it fronts [the API](api-contract.md) and calls those routes, never the services behind them
- **joins:** `web/AccessToken` (same bearer), `web/HostGuard` (an agent container's `host.docker.internal` must be in `MC_CORS_ORIGINS`), `web/WebConfig` (`mcp` is a non-SPA path), `docs/api.md` (its reference text)
- **looks-like-but-is-not:** the MCP server catalog (`mcp/`, `/api/mcp-servers`) and an agent's own `mcp_servers` config — both are what agents consume; this is what agents consume *Mission Control through*

## If you change this

- **Hits:** `docs/api.md` (the "MCP endpoint" section is the contract), [architecture.md](../../../architecture.md) env table and security notes, `deploy/compose.yml` (`MC_MCP_MODE`), the Dockerfile and `pom.xml` (bundle `api.md` into the jar)
- **Does not hit:** adding or renaming a REST route needs **no** MCP change — the gateway reaches it already. `api-contract.txt` and the frontend are untouched.

## Surfaces

| Surface | Role |
|---|---|
| any MCP-capable agent | calls `tools/list`, `api_reference`, `api_call` |
| `HttpSurfaceTest` sweeps | cover `POST /mcp` for free: no 5xx on a bad body, 401 without a token |
| FE | none |

## See

- Source: `applications/mission-control-server/src/main/java/io/hermes/missioncontrol/mcpendpoint/`
- Contract: [../../../api.md](../../../api.md)
- Why and security: [../../../architecture.md](../../../architecture.md)
