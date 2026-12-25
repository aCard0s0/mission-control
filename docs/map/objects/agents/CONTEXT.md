# agents — hermes' own state, read and written on hermes' terms

The UI's **Agent** is a **profile** inside a container. One container holds several. Every route
here is keyed `(hostId, containerId, profileName)`.

| Card | One line |
|---|---|
| [profile](profile.md) | the agent identity: SOUL, config, skills, sessions. All the paths and the CLI spelling. |
| [cron-job](cron-job.md) | scheduled runs. Hermes fires them; we manage them. |
| [headless-run](headless-run.md) | one prompt worked on without a terminal. Claude Code; kept in the container. |
| [schedule](schedule.md) | agents run on time, in order. Ours, in SQLite, for a framework with no scheduler. |
| [webhook-subscription](webhook-subscription.md) | inbound routes. A port is published only when a deploy asks; reachability is read from the daemon. |
| [profile-template](profile-template.md) | dashboard-owned — a recipe, in SQLite. |

Stubs with no card body: skills (`HermesSkills`), sessions (`HermesSessions`), SOUL and config
(`HermesConfigEditor`, `HermesModelConfig`, `YamlValues`), integrations, gateway state
(`HermesGatewayState`, `HermesGatewayLogs`). See [../_index.md](../_index.md).

## The rule that governs this whole cluster

**Reads come from the files hermes owns. Writes go through its CLI — except for whole
documents whose shape we own.**

Not a style choice, and the exception is not a loophole. Hermes parses schedule expressions,
mints job ids, generates HMAC secrets and owns its config schema, so a write we compose
ourselves is a second implementation of its rules. Reading its JSON is stable; parsing its
printed tables is presentation and drifts on any release.

The exception is for documents hermes only stores: `SOUL.md`, `MEMORY.md`, `config.yaml`,
`.env`, a skill's files. There is no CLI for those — or, for skill uninstall, the CLI prompts
and cannot be driven through a non-tty exec — so they are written straight through the seam.
[../../processes/profile-edit.md](../../processes/profile-edit.md) names both writers and the
rule that picks between them.

Both sides live in one place each: `HermesContainerFiles` owns the exec seam, `HermesCli` owns
how a profile-scoped hermes command is spelled (`framework/hermes/HermesCli.java:25`).
