-- Dashboard-owned state only. Hermes containers, profiles, jobs, and files
-- live in the containers themselves and are always read through.

CREATE TABLE IF NOT EXISTS docker_hosts (
  id         TEXT PRIMARY KEY,
  name       TEXT NOT NULL,
  url        TEXT NOT NULL UNIQUE,
  kind       TEXT NOT NULL CHECK (kind IN ('local', 'remote')),
  created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS board_tasks (
  id           TEXT PRIMARY KEY,
  container_id TEXT NOT NULL,
  agent_id     TEXT,
  title        TEXT NOT NULL,
  col          TEXT NOT NULL CHECK (col IN ('queued', 'running', 'review', 'done')),
  priority     TEXT NOT NULL CHECK (priority IN ('low', 'med', 'high')),
  tags         TEXT,
  created_at   INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_board_tasks_container ON board_tasks (container_id);

-- Self-hosted inference endpoints an operator registered: ollama, or anything
-- OpenAI-compatible. Only the URL is stored — which protocol answers there is a
-- property of the server and is probed, so it is never written down. Shipped as
-- `model_providers`; SchemaUpgrades moves an older database across.
CREATE TABLE IF NOT EXISTS inference_endpoints (
  id         TEXT PRIMARY KEY,
  name       TEXT NOT NULL,
  url        TEXT NOT NULL UNIQUE,
  created_at INTEGER NOT NULL
);

-- Reusable agent blueprints (soul, memory, skills, MCP servers, encrypted keys)
-- applied when deploying a new agent. Distinct from a live in-container profile.
CREATE TABLE IF NOT EXISTS profile_templates (
  id          TEXT PRIMARY KEY,
  name        TEXT NOT NULL UNIQUE,
  icon        TEXT,   -- added after this table shipped; see SchemaUpgrades
  description TEXT,
  category    TEXT,   -- added after this table shipped; see SchemaUpgrades
  provider    TEXT,
  model       TEXT,
  base_url    TEXT,
  cwd         TEXT,
  soul        TEXT,
  memory      TEXT,
  skills      TEXT, library_skill_ids TEXT, guide_ids TEXT,   -- JSON arrays: Skills Hub ids; library skill ids and guide ids (added later; see SchemaUpgrades)
  mcp_servers TEXT,   -- JSON array of McpServerSpec
  secrets     TEXT,   -- JSON array of {key, enc} (AES-GCM ciphertext)
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL
);

-- Reusable MCP server catalog. Deployment details remain structured JSON; secret
-- values inside it are AES-GCM envelopes produced by SecretCipher.
CREATE TABLE IF NOT EXISTS mcp_servers (
  id               TEXT PRIMARY KEY,
  name             TEXT NOT NULL COLLATE NOCASE UNIQUE,
  description      TEXT,
  -- where this server comes from, for a human to go and read. Documentation, like
  -- `description`, and deliberately NOT inside config_json: that column is how the thing is
  -- run, and nothing here ever reaches a profile's MCP config.
  repo_url         TEXT,
  kind             TEXT NOT NULL CHECK (kind IN ('managed', 'external', 'stdio')),
  host_id          TEXT,
  service_key      TEXT UNIQUE,
  config_json      TEXT NOT NULL,
  desired_state    TEXT NOT NULL,
  runtime_state    TEXT NOT NULL,
  operation_state  TEXT NOT NULL,
  operation_error  TEXT,
  revision         INTEGER NOT NULL,
  applied_revision INTEGER NOT NULL,
  seed_key         TEXT UNIQUE,
  check_status     TEXT,
  check_error      TEXT,
  checked_at       INTEGER,
  latency_ms       INTEGER,
  created_at       INTEGER NOT NULL,
  updated_at       INTEGER NOT NULL,
  CHECK ((kind = 'managed' AND host_id IS NOT NULL AND service_key IS NOT NULL)
      OR (kind <> 'managed' AND host_id IS NULL AND service_key IS NULL))
);

CREATE INDEX IF NOT EXISTS idx_mcp_servers_host ON mcp_servers (host_id);

-- Records that prevent deleted managed-server data volumes from becoming
-- invisible/orphaned. Purging is an explicit, separately confirmed API action.
CREATE TABLE IF NOT EXISTS mcp_retained_resources (
  id          TEXT PRIMARY KEY,
  server_id   TEXT NOT NULL,
  server_name TEXT NOT NULL,
  host_id     TEXT NOT NULL,
  type        TEXT NOT NULL CHECK (type IN ('volume')),
  name        TEXT NOT NULL,
  created_at  INTEGER NOT NULL,
  UNIQUE (host_id, type, name)
);

CREATE INDEX IF NOT EXISTS idx_mcp_retained_server ON mcp_retained_resources (server_id);

CREATE TABLE IF NOT EXISTS mcp_registry_meta (
  key   TEXT PRIMARY KEY,
  value TEXT NOT NULL
);

-- A catalog link augments, but never replaces, the Agent's own materialized MCP
-- configuration. Disabling an Agent entry therefore leaves this row and its
-- connection details available for a later reconnect.
CREATE TABLE IF NOT EXISTS mcp_agent_links (
  host_id         TEXT NOT NULL,
  container_id    TEXT NOT NULL,
  profile         TEXT NOT NULL,
  alias           TEXT NOT NULL,
  server_id       TEXT NOT NULL,
  synced_revision INTEGER NOT NULL,
  created_at      INTEGER NOT NULL,
  updated_at      INTEGER NOT NULL,
  PRIMARY KEY (host_id, container_id, profile, alias),
  FOREIGN KEY (server_id) REFERENCES mcp_servers(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_mcp_agent_links_server ON mcp_agent_links (server_id);

-- A named set of catalog entries, deployable onto an agent in one action. The only group
-- table in this schema whose noun does something: the other two file a library, this one
-- also has a deploy.
--
-- It records NO agents, deliberately. Deploying a group connects each of its servers to one
-- agent, and every one of those connections is already a row in mcp_agent_links. Which agents
-- a group reaches is derived from those links, so the count can only ever say what the links
-- say. A stored group-to-agent association would be a second source of truth: disconnect one
-- server on the agent's own MCP tab and it would still claim the group was connected.
--
-- Many-to-many in both directions falls out of that with no table saying so — the same group
-- deploys onto as many agents as you like, an agent's links may come from several groups and
-- from servers connected individually, and a server in two groups counts toward both.
--
-- `server_ids` holds ids and not foreign keys, unlike mcp_agent_links.server_id: this is a
-- JSON list, so there is nothing for a REFERENCES clause to attach to. An entry deleted from
-- the catalog is reported as skipped by a deploy rather than silently dropped.
CREATE TABLE IF NOT EXISTS mcp_groups (
  id          TEXT PRIMARY KEY,
  -- a label. Unlike an alias in mcp_agent_links it never reaches a profile's config, so it
  -- carries no charset rule. NOCASE UNIQUE because two headers reading the same is the one
  -- way this list becomes unreadable.
  name        TEXT NOT NULL COLLATE NOCASE UNIQUE,
  description TEXT,
  server_ids  TEXT,   -- JSON array of mcp_servers.id
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL
);

-- The prompt library: dashboard-owned text an operator keeps for later, with a
-- category, notes and tags. Nothing inside a Hermes container reads it.
CREATE TABLE IF NOT EXISTS prompts (
  id         TEXT PRIMARY KEY,
  title      TEXT NOT NULL,
  body       TEXT NOT NULL,
  category   TEXT NOT NULL,
  notes      TEXT,
  tags       TEXT,   -- JSON array of strings
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_prompts_category ON prompts (category);

-- How the prompt library is filed: a named set of prompts. Organization only — nothing here
-- has behaviour, and dropping a group leaves every prompt it named in the library.
--
-- A different axis from prompts.category and prompts.tags, which are a word and a loose label
-- on one row: a group is a record, so it can be renamed, described and emptied as a unit.
--
-- `prompt_ids` holds ids, not foreign keys — same reason as skill_groups: production runs
-- with `PRAGMA foreign_keys` off, so a CASCADE would be decoration. Resolved on read, and
-- what is gone is dropped.
CREATE TABLE IF NOT EXISTS prompt_groups (
  id          TEXT PRIMARY KEY,
  -- a label, and nothing writes it anywhere, so no charset rule. NOCASE UNIQUE because two
  -- headers reading the same is the one way this list becomes unreadable.
  name        TEXT NOT NULL COLLATE NOCASE UNIQUE,
  description TEXT,
  prompt_ids  TEXT,   -- JSON array of prompts.id
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL
);

-- Records that the sample prompt has already been seeded, so one an operator
-- deleted does not come back on the next boot.
CREATE TABLE IF NOT EXISTS prompt_meta (
  key   TEXT PRIMARY KEY,
  value TEXT NOT NULL
);

-- The skill library: dashboard-owned rows an operator deploys onto one agent.
-- Two origins holding different things. A `hub` row is a pointer — the Skills Hub
-- owns the content, so a deploy shells `hermes skills install`. A `local` row owns
-- its files: authored here, or imported off an agent, and a deploy writes them into
-- the profile's skills dir. Storing a copy of a hub skill would be a second source
-- of truth that goes stale silently, which is the whole reason for the split.
CREATE TABLE IF NOT EXISTS skills (
  id          TEXT PRIMARY KEY,
  kind        TEXT NOT NULL CHECK (kind IN ('hub', 'local')),
  -- what `hermes skills install` is handed for a hub row, and the directory name a
  -- local row is written into. Same charset rule as a profile name
  -- (ProfileSpec.NAME_PATTERN), because both end up in an argv and in a container
  -- path. NOCASE unique so `pdf` and `PDF` cannot both address skills/pdf on a
  -- case-insensitive filesystem.
  name        TEXT NOT NULL COLLATE NOCASE UNIQUE,
  description TEXT,
  category    TEXT NOT NULL,
  -- Provenance, and what the on-demand update check will read. Nothing is ever
  -- cloned or fetched to produce a deploy — the URL is a link.
  repo_url    TEXT,
  version     TEXT,
  files       TEXT,   -- JSON array of {path, body}; NULL for a hub row
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_skills_category ON skills (category);

-- A guide: prose that teaches how to use several skills together, with the MCP servers
-- they need. Deploying one puts every skill on the agent, links every MCP server, and
-- writes the prose itself into the agent's skills dir as an umbrella SKILL.md — which is
-- what hermes' own curator authors, and the reason a guide is more than a note: the agent
-- reads it too, so it knows when to reach for the set rather than the parts.
--
-- The id lists are deliberately not foreign keys. Production runs with sqlite's default
-- `PRAGMA foreign_keys` off, so a CASCADE here would be decoration; a guide resolves its
-- ids at deploy time and reports the ones that are gone instead.
CREATE TABLE IF NOT EXISTS skill_guides (
  id             TEXT PRIMARY KEY,
  -- also the directory name the umbrella skill is written into, so it carries the same
  -- charset rule as a skill name (ProfileSpec.NAME_PATTERN)
  name           TEXT NOT NULL COLLATE NOCASE UNIQUE,
  description    TEXT,
  body           TEXT NOT NULL,   -- markdown; becomes the umbrella SKILL.md's body
  category       TEXT NOT NULL,
  skill_ids      TEXT,   -- JSON array of skills.id
  mcp_server_ids TEXT,   -- JSON array of mcp_servers.id
  created_at     INTEGER NOT NULL,
  updated_at     INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_skill_guides_category ON skill_guides (category);

-- How the skill library is filed: a named set of skills, and optionally the guide that
-- explains them. Organization only — nothing here reaches an agent, there is no deploy, and
-- dropping a group leaves every skill it named in the library.
--
-- A different axis from skills.category, which is one word on one skill: a group is a row, so
-- it can be renamed, described, pointed at a guide, and hold skills that disagree about their
-- category.
--
-- `skill_ids` and `guide_id` are ids and not foreign keys, for the reason the note on
-- skill_guides gives — production runs with `PRAGMA foreign_keys` off, so a CASCADE would be
-- decoration. Both are resolved on read and what is gone is marked.
CREATE TABLE IF NOT EXISTS skill_groups (
  id          TEXT PRIMARY KEY,
  -- a label, not a directory name: nothing writes a group to disk, so unlike a skill's or a
  -- guide's name this carries no charset rule. NOCASE UNIQUE because two headers reading the
  -- same is the one way this list becomes unreadable.
  name        TEXT NOT NULL COLLATE NOCASE UNIQUE,
  description TEXT,
  skill_ids   TEXT,   -- JSON array of skills.id
  guide_id    TEXT,   -- skill_guides.id, or NULL: the association is the optional half
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL
);

-- Model ids fetched from a provider's own API by the background refresh, so the
-- picker offers what the provider actually serves today rather than the curated
-- list this app shipped with. Only providers whose listing endpoint needs no
-- credential are refreshed; see ModelCatalogService.PUBLIC_CATALOGS.
--
-- `position` keeps the provider's own ordering. Both the curated list and a live
-- read preserve their source's order, and a refreshed list that alpha-sorted
-- itself would put the picker in a different order depending on where its
-- contents came from.
CREATE TABLE IF NOT EXISTS model_catalog (
  provider   TEXT NOT NULL,
  model_id   TEXT NOT NULL,
  position   INTEGER NOT NULL,
  fetched_at INTEGER NOT NULL,
  PRIMARY KEY (provider, model_id)
);

CREATE INDEX IF NOT EXISTS idx_model_catalog_provider ON model_catalog (provider, position);

-- A credential saved once and offered as a dropdown wherever a key is typed: an agent's .env,
-- the create-agent dialog, a blueprint's keys tab.
--
-- A bundle of entries rather than a single key, because that is the shape of the real things.
-- HermesEnvCatalog.MESSAGING pairs a token with a home channel (TELEGRAM_BOT_TOKEN +
-- TELEGRAM_HOME_CHANNEL), and a self-hosted provider takes a base URL alongside its key. One
-- row per key would make an operator save and pick those halves separately.
--
-- `entries_json` is a JSON array of {key, value, secret} — the same shape as the StoredValue
-- list inside mcp_servers.config_json. A secret entry's value is an `enc:v1:` envelope from
-- SecretCipher; a non-secret entry's is plaintext, and is the only kind a response may carry.
--
-- Autofill only: picking a credential copies its value into the target then and there, and
-- nothing records that it happened. There is deliberately no link back from an agent, a
-- blueprint or a container to the row that filled it — a profile's .env is a file inside a
-- container, so rotating this row could not propagate to it without a re-push either way.
CREATE TABLE IF NOT EXISTS credentials (
  id           TEXT PRIMARY KEY,
  -- a label, not an env key. NOCASE UNIQUE because the name is what the dropdown shows, and
  -- two options reading the same makes the picker a guess.
  name         TEXT NOT NULL COLLATE NOCASE UNIQUE,
  description  TEXT,
  entries_json TEXT NOT NULL,
  created_at   INTEGER NOT NULL,
  updated_at   INTEGER NOT NULL
);


-- Commands, file changes, agent runs and schedule changes: when, by which door, on what, and how
-- it ended. `detail` is a name (a program, a path, an id) and never a value. Trimmed on insert by
-- AuditLog, which is why the id only ever grows.
CREATE TABLE IF NOT EXISTS audit_log (
  id      INTEGER PRIMARY KEY AUTOINCREMENT,
  at      INTEGER NOT NULL,
  via     TEXT NOT NULL,   -- rest | mcp | schedule
  target  TEXT,
  route   TEXT NOT NULL,
  detail  TEXT,
  outcome TEXT NOT NULL
);


-- Agents run on time by this server, for a framework that has no scheduler of its own. `spec` is
-- what was asked for and `cycle` what is being done about it, both JSON: nothing queries inside
-- them. `cycle` is written before it is acted on, which is what a restart picks up.
CREATE TABLE IF NOT EXISTS schedules (
  id           TEXT PRIMARY KEY,
  host_id      TEXT NOT NULL,
  container_id TEXT NOT NULL,
  name         TEXT NOT NULL,
  spec         TEXT NOT NULL,
  state        TEXT NOT NULL,   -- active | paused | stopping | ended
  end_reason   TEXT,            -- repeat | until | stopped | container_gone
  created_at   INTEGER NOT NULL,
  ended_at     INTEGER,
  next_run_at  INTEGER,         -- null while paused, and once no cycle is left to start
  started      INTEGER NOT NULL DEFAULT 0,
  done         INTEGER NOT NULL DEFAULT 0,
  skipped      INTEGER NOT NULL DEFAULT 0,
  failed       INTEGER NOT NULL DEFAULT 0,
  cycle        TEXT,
  results      TEXT NOT NULL
);

-- What each of them did. The latest 500 of a schedule are kept.
CREATE TABLE IF NOT EXISTS schedule_events (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  schedule_id TEXT NOT NULL,
  at          INTEGER NOT NULL,
  level       TEXT NOT NULL,    -- info | warn | error
  agent       TEXT,             -- null when it is about the whole schedule
  msg         TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_schedule_events ON schedule_events (schedule_id, id);


-- Shells the web terminal started in a container and does not know to be gone. A row is written
-- before its shell starts, so that the next server finds the ones this one leaves behind.
CREATE TABLE IF NOT EXISTS terminal_shells (
  id           TEXT PRIMARY KEY,   -- in the shell's own environment, as MC_TERMINAL
  host_id      TEXT NOT NULL,
  container_id TEXT NOT NULL,
  user         TEXT                -- null for the image's own
);
