# Hermes Mission Control

Operations dashboard for [Hermes Agent](https://hermes-agent.nousresearch.com/), OpenClaw and Claude Code deployments — deploy and inspect agent containers across Docker hosts, watch live telemetry and logs, and perform small safe edits.

> Read and visualize almost everything. Edit only the smallest safe config surface.

Documentation: [docs/map/](docs/map/) (edit map — start here) · [docs/architecture.md](docs/architecture.md) · [docs/api.md](docs/api.md) · [docs/testing.md](docs/testing.md) · [docs/mission_control_guidelines.md](docs/mission_control_guidelines.md)

## Modules

| Module | Stack | Role |
|---|---|---|
| [applications/mission-control-fe](applications/mission-control-fe) | Angular 22, signals, GSAP, CDK | "Night Ops" dashboard UI |
| [applications/mission-control-server](applications/mission-control-server) | Spring Boot 3.5, Java 24, SQLite, docker-java | Docker gateway API + serves the UI |

Both ship in **one container**: Spring Boot serves the Angular build and the API on the same origin.

## Quick start (Docker)

```bash
./mc start --build      # build combined image + deploy behind tailscale (default)
./mc start --ts=off     # no tailscale at all — http://127.0.0.1:8080
./mc start --local      # tailnet + a loopback port (bypasses the ACL — see the runbook)
./mc start --ts=off --port=9000          # …on a custom port
./mc status             # which flavor is running, where
./mc logs -f            # follow app logs
./mc token              # the access token the dashboard asks for
```

Both flavors mount `/var/run/docker.sock` so the dashboard can manage Hermes containers and its dedicated `mission-control-mcp` Compose project, plus a `mission-control-data` volume for SQLite and generated Compose state. `./mc` generates a persistent encryption key and the dashboard's access token in the gitignored `.mission-control.env` on first start; sign in with what `./mc token` prints, once per browser. Mounting the socket grants daemon-level access — see the security notes in [docs/architecture.md](docs/architecture.md).

The **MCP Servers** page owns a separate Compose project named
`mission-control-mcp` on each registered Docker host. On the first run it seeds
Playwright, Context7, Sequential Thinking, and Postgres MCP on the local daemon,
pulling/creating their containers in the stopped state. Seed ports are internal
to `mission-control-mcp-net`; publish a port and configure an explicit
cross-host URL only when Agents on another daemon must reach it. Mission Control
never adopts or changes a pre-existing project named `mcp`.

## Remote access (tailscale)

The default `./mc start` flavor ([deploy/](deploy)) runs the image behind a tailscale sidecar in userspace mode — reachable from any of your devices at `https://mission-control.<tailnet>.ts.net`, with TLS terminated by Tailscale Serve, and unreachable from the LAN or internet (no host ports published). The dashboard mounts the host docker socket and asks for one shared access token, so the tailnet ACL in [deploy/acl.hujson](deploy/acl.hujson) still decides who may reach it at all. Runbook: [docs/deployment-tailscale.md](docs/deployment-tailscale.md).

## Development

```bash
# backend — http://localhost:8080
export MC_AUTH_TOKEN=$(openssl rand -hex 32); echo "$MC_AUTH_TOKEN"   # what the UI asks for
mvn -q install -DskipTests -Djacoco.skip=true   # once, and after a change under libs/
cd applications/mission-control-server && MC_ALLOW_DEV_KEY=true mvn spring-boot:run

# frontend — http://localhost:4300 (proxies /api and /health to :8080)
cd applications/mission-control-fe && npm install && npm start
```

The backend is a Maven reactor rooted at `pom.xml`: `mvn test` from the root builds the framework libraries under `libs/` and then the server. The frontend builds from its own directory.

The frontend always talks to the backend — run both, and `npm start` proxies `/api` and `/health` to `:8080`. There is no demo-data mode: an unreachable backend shows an empty dashboard and a banner saying so, rather than inventory nobody can act on.

## Status

Working today: Docker hosts (local socket + remote `tcp://`), container inventory/stats/logs/lifecycle, a persisted MCP server catalog with managed Compose services and external endpoints, a persisted ops board, a prompt library, and Hermes profile introspection/editing for SOUL, config, setup, skills, MCP connections, integrations, and sessions. Scheduled jobs and inbound webhooks drive hermes' own `cron` and `webhook`
commands — Mission Control manages them but never carries webhook traffic itself, so a route
stays unreachable from outside the docker network until an operator exposes the agent's
listener deliberately.

Claude Code runs in an image built here, because Anthropic publishes none:

```bash
./mc build claude-code
```

Then deploy it from the dashboard like any other container, and sign in with `/login` from the
agent's terminal or give the agent an API key. What it supports and what it does not:
[docs/architecture.md](docs/architecture.md#claude-code-containers).

For everything the dashboard has no button for there is the web terminal, and next to it a
searchable **CLI Reference**:
pick a profile and every line carries its `-p`, then insert one at the prompt — unrun, so
pressing Enter stays your decision.
