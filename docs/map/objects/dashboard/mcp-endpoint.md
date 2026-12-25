---
type: object
cluster: dashboard
universe: live
status: verified
verified: claude/mcp-server-subagent-orchestration-7fc7f3 @ a890433 · 2026-12-21
entity: applications/mission-control-server/src/main/java/missioncontrol/mcpendpoint/McpEndpointController.java
---

# MCP endpoint

Mission Control itself served over MCP at `POST /mcp`, package `mcpendpoint/` — **not** the
[MCP server catalog](../mcp/CONTEXT.md) in `mcp/`, which is the servers agents connect *to*.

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
  (`mcpendpoint/McpEndpointController.java:123`); the session playbook a client is handed is
  `INSTRUCTIONS` (`mcpendpoint/McpEndpointController.java:54`)
- `ApiGateway` — `api_call`: the path guard (`mcpendpoint/ApiGateway.java:235`), read mode
  (`mcpendpoint/ApiGateway.java:126`), the secret-route deny (`mcpendpoint/ApiGateway.java:68`),
  the body cap (`mcpendpoint/ApiGateway.java:43`) and the in-flight cap
  (`mcpendpoint/ApiGateway.java:58`). It marks its loopback request
  (`mcpendpoint/ApiGateway.java:168`) and refuses a write carrying the redaction placeholder
  (`mcpendpoint/ApiGateway.java:176`)
- `McpExecSwitch` — on a request carrying that mark, refuses exec, file changes, saved credentials
  and wider permissions while `MC_MCP_EXEC` is off (`audit/McpExecSwitch.java:35`). `AuditInterceptor` asks it
  for every route marked `@Audited(needsMcpExec = true)` (`audit/AuditInterceptor.java:45`); `ScheduleEngine` and `AgentRunsController` ask it about a
  request, `AgentMcpController` about a credential reference, and `RoutedProfiles` about skills and MCP
  servers of a framework that has headless runs (`agents/RoutedProfiles.java:60`)
- `RedactedOverMcp` — on a request carrying that mark, writes a profile's `configYaml` without
  comments or secrets (`agents/api/RedactedOverMcp.java:115`)
- `ApiReference` — `api_reference`: the live route list and the sections of `docs/api.md`
  (`mcpendpoint/ApiReference.java:82`), bundled into the jar by the pom's
  `bundle-api-reference` execution at `classpath:/mcp/api.md` (`mcpendpoint/ApiReference.java:26`)
- `McpMode` — `off | read | full` from `MC_MCP_MODE`; `off` leaves the controller unregistered
  (`mcpendpoint/McpMode.java:38`)

## Connected to

- **owns:** the JSON-RPC surface and the two tools; nothing in SQLite
- **owned-by:** nothing; it fronts [the API](api-contract.md) and calls those routes, never the services behind them
- **joins:** the access token (`web/AccessToken.java:75`, same bearer), the host guard (`web/HostGuard.java:52` — an agent container's `host.docker.internal` must be in `MC_CORS_ORIGINS`), the SPA fallback (`web/WebConfig.java:89`, `mcp` is a non-SPA path), `agents/api/AgentProfileDto.java:18` (the field the gateway redacts), `docs/api.md` (its reference text)
- **looks-like-but-is-not:** the MCP server catalog (`mcp/`, `/api/mcp-servers`) and an agent's own `mcp_servers` config — both are what agents consume; this is what agents consume *Mission Control through*

## If you change this

- **Hits:** `docs/api.md` (the "MCP endpoint" section is the contract), [architecture.md](../../../architecture.md) env table and security notes, `deploy/compose.yml` (`MC_MCP_MODE`, `MC_MCP_EXEC`), the Dockerfile and `pom.xml` (bundle `api.md` into the jar)
- **Does not hit:** adding or renaming a REST route needs **no** MCP change — the gateway reaches it already. One that runs code or changes files does need `@Audited(needsMcpExec = true)`. `api-contract.txt` and the frontend are untouched.

## Surfaces

| Surface | Role |
|---|---|
| any MCP-capable agent | calls `tools/list`, `api_reference`, `api_call` |
| `HttpSurfaceTest` sweeps | cover `POST /mcp` for free: no 5xx on a bad body, 401 without a token |
| `McpServerE2ETest` | the booted app driven by the official SDK client; also pins the secret-route deny to the live handler mapping |
| FE | none |

## See

- Source: `applications/mission-control-server/src/main/java/missioncontrol/mcpendpoint/`
- Contract: [../../../api.md](../../../api.md)
- Why and security: [../../../architecture.md](../../../architecture.md)
