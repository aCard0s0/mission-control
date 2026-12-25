// Headless runs of one agent, whose folder is ROOT. What starts one is answered at once; the run
// belongs to a supervisor process of its own from then on, so that nothing outside the container
// has to stay connected for it: not the caller, and not Mission Control.
//
// A run is the folder .mission-control/runs/<id>:
//   run.json    what is known about it; only ever replaced whole
//   prompt      what the agent is asked, fed to it on stdin so that no process list shows it
//   supervisor  the pid that looks after it
//   cancel      exists once somebody asked for its end
//   stdout, stderr of the agent
const { spawn, execFileSync } = require('child_process');
const os = require('os');

const RUNS = path.join(ROOT, '.mission-control', 'runs');
const KEEP = 200;            // runs, the oldest go first
const MAX_QUEUED = 20;
const LAUNCH_MS = 30_000;    // for a supervisor to say it is there
const GRACE_MS = 10_000;     // between asking a run to stop and killing it
const POLL_MS = 500;
const MAX_RESULT = 60_000;   // characters; the whole text is in the session
const MAX_INPUT = 2_000;     // of what a denied tool was to be called with
const EFFORTS = ['low', 'medium', 'high', 'xhigh'];
const MODES = ['default', 'acceptEdits', 'auto', 'dontAsk', 'plan'];

const folder = (id, file = '') => path.join(RUNS, id, file);
const read = file => { try { return fs.readFileSync(file, 'utf8'); } catch (e) { if (gone(e)) return null; throw e; } };
const recorded = id => JSON.parse(read(folder(id, 'run.json')));
const ended = run => run.status !== 'queued' && run.status !== 'running';
const cut = (text, length) => text.length > length ? text.slice(0, length) + '…' : text;
const sleep = ms => new Promise(done => setTimeout(done, ms));

const save = run => {
  const draft = folder(run.runId, 'run.json.new');
  fs.writeFileSync(draft, JSON.stringify(run), { mode: 0o600 });
  fs.renameSync(draft, folder(run.runId, 'run.json'));
};

const ps = (...options) => {
  try {
    return execFileSync('ps', options, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 1 << 26 });
  } catch (e) {
    if (typeof e.status !== 'number') throw e;
    return '';   // no such process
  }
};

const supervising = id => ['supervise', ROOT, JSON.stringify({ runId: id })];

/** By its command line, not its pid alone: after a restart that pid is some other process. */
const supervised = run => {
  const pid = read(folder(run.runId, 'supervisor'));
  if (!pid) return Date.now() - run.createdAt < LAUNCH_MS;
  return ps('-ww', '-o', 'args=', '-p', pid).trimEnd().endsWith(supervising(run.runId).join(' '));
};

/** A run as it stands, or null. One that nobody looks after any more has ended without saying so. */
const load = id => {
  const run = recorded(id);
  if (!run || ended(run) || supervised(run)) return run;
  const again = recorded(id);   // it may have ended between the two looks
  return !again || ended(again) ? again : {
    ...again, status: 'error', error: 'interrupted: its process is gone, most likely because the container stopped',
  };
};

/** Every run, newest first. */
const all = () => {
  let ids = [];
  try { ids = fs.readdirSync(RUNS); } catch (e) { if (!gone(e)) throw e; }
  return ids.filter(id => !id.startsWith('.')).map(load).filter(Boolean)
    .sort((a, b) => b.createdAt - a.createdAt);
};

const one = () => load(args.runId) ?? refuse('missing', `unknown run: ${args.runId}`);

/** What the agent's own settings say about its runs; what they do not say is null. */
const saved = () => {
  let settings;
  try { settings = JSON.parse(read(path.join(ROOT, 'settings.json'))); } catch {
    refuse('invalid', 'settings.json is not valid JSON — fix it from the terminal');
  }
  const known = (value, values) => values.includes(value) ? value : null;
  return {
    effort: known(settings.effortLevel, EFFORTS),
    // a mode that asks nobody (bypassPermissions) is not taken over from a session
    permissionMode: known(settings.permissions?.defaultMode, MODES),
  };
};

const command = run => [
  path.basename(ROOT), '-p', '--output-format', 'json', '--permission-mode', run.permissionMode,
  ...run.model ? ['--model', run.model] : [],
  ...run.effort ? ['--effort', run.effort] : [],
  ...run.allowedTools.length ? ['--allowedTools', ...run.allowedTools] : [],
  ...run.disallowedTools.length ? ['--disallowedTools', ...run.disallowedTools] : [],
];

const signal = (pid, name) => { try { process.kill(pid, name); } catch { /* gone already */ } };

const descendants = root => {
  const children = new Map();
  for (const line of ps('-eo', 'pid=,ppid=').split('\n')) {
    const [pid, parent] = line.trim().split(/\s+/).map(Number);
    if (pid) children.set(parent, [...children.get(parent) ?? [], pid]);
  }
  const found = [];
  for (const queue = [root]; queue.length;) {
    const next = children.get(queue.shift()) ?? [];
    found.push(...next);
    queue.push(...next);
  }
  return found;
};

/** What the agent printed, as the end of its run. {@code why} is set when it did not end by itself. */
const outcome = (run, code, why) => {
  const printed = read(folder(run.runId, 'stdout')) ?? '';
  const complaint = (read(folder(run.runId, 'stderr')) ?? '').trim();
  let answer = null;
  try {
    answer = JSON.parse(printed);
    if (Array.isArray(answer)) answer = answer.findLast(message => message.type === 'result');   // "verbose" is set
  } catch { /* said below */ }
  const text = typeof answer?.result === 'string' ? answer.result : null;
  const status = why ?? (code === 0 && answer && !answer.is_error ? 'ok' : 'error');
  let error = null;
  if (status === 'timed_out') error = `stopped after ${run.timeoutSeconds} seconds`;
  if (status === 'error') {
    error = answer?.is_error ? text || answer.subtype
      : answer ? complaint || `the agent exited with ${code}`
      : complaint || `the agent did not answer in JSON: ${printed.trim() || 'it printed nothing'}`;
  }
  return {
    ...run, status, endedAt: Date.now(), exitCode: code, turns: answer?.num_turns ?? null,
    sessionId: answer?.session_id ?? null, error: error && cut(error, 4_000),
    result: text?.slice(0, MAX_RESULT) ?? null, resultTruncated: (text?.length ?? 0) > MAX_RESULT,
    denials: (answer?.permission_denials ?? []).map(denial => ({
      tool: String(denial.tool_name), input: cut(JSON.stringify(denial.tool_input ?? null), MAX_INPUT),
    })),
  };
};

/**
 * ponytail: every run that waits holds a node process, twenty at most. One supervisor per agent
 * would hold one, and would need a handover for the run that arrives as it leaves.
 */
async function supervise() {
  const id = args.runId;
  fs.writeFileSync(folder(id, 'supervisor'), String(process.pid), { mode: 0o600 });
  let run = recorded(id);
  const cancelled = () => fs.existsSync(folder(id, 'cancel'));
  // one at a time: runs of an agent share its settings, its history and its login
  const waits = () => all().some(other => !ended(other) && other.createdAt < run.createdAt);
  while (!cancelled() && waits()) await sleep(POLL_MS);
  if (cancelled()) return save({ ...run, status: 'cancelled', endedAt: Date.now() });

  save(run = { ...run, status: 'running', startedAt: Date.now() });
  const deadline = performance.now() + run.timeoutSeconds * 1000;
  // a group of its own, so that it can be stopped whole without stopping this
  const agent = spawn('claude-agent', command(run), { detached: true, stdio: [
    fs.openSync(folder(id, 'prompt'), 'r'), fs.openSync(folder(id, 'stdout'), 'w', 0o600),
    fs.openSync(folder(id, 'stderr'), 'w', 0o600)] });
  let code = null;
  const exit = new Promise(done => {
    agent.on('error', () => done(code = 127));
    agent.on('exit', (status, name) => done(code = status ?? 128 + os.constants.signals[name]));
  });
  let why = null;
  while (code === null && !why) {
    await Promise.race([exit, sleep(POLL_MS)]);
    if (code === null) why = cancelled() ? 'cancelled' : performance.now() > deadline ? 'timed_out' : null;
  }
  if (why) {
    // listed before it is asked to go: once a parent is gone, nothing says whose its children were
    const family = descendants(agent.pid);
    [-agent.pid, ...family].forEach(pid => signal(pid, 'SIGTERM'));
    await Promise.race([exit, sleep(GRACE_MS)]);
    [-agent.pid, ...family, ...descendants(agent.pid)].forEach(pid => signal(pid, 'SIGKILL'));
    await exit;
  }
  save(outcome(run, code, why));
}

const operations = {
  start() {
    const prompt = stdin(args.length);
    // asked for twice is launched once: the first answer may have been lost on its way
    const known = load(args.runId);
    if (known) return known;
    const runs = all();
    if (runs.filter(run => run.status === 'queued').length >= MAX_QUEUED) {
      refuse('conflict', `${MAX_QUEUED} runs of this agent are waiting already`);
    }
    runs.filter(ended).slice(KEEP - 1).forEach(run => fs.rmSync(folder(run.runId), { recursive: true, force: true }));
    const defaults = saved();
    const run = {
      runId: args.runId, status: 'queued',
      // the order they run in, so no two are the same
      createdAt: Math.max(Date.now(), (runs[0]?.createdAt ?? 0) + 1),
      startedAt: null, endedAt: null, timeoutSeconds: args.timeoutSeconds,
      prompt: cut(prompt.toString('utf8').trim(), 200), model: args.model,
      effort: args.effort ?? defaults.effort,
      permissionMode: args.permissionMode ?? defaults.permissionMode ?? 'dontAsk',
      allowedTools: args.allowedTools ?? [], disallowedTools: args.disallowedTools ?? [],
      exitCode: null, turns: null, sessionId: null, error: null, result: null, resultTruncated: false, denials: [],
    };
    // complete before it has its name: a run is there whole or not at all
    const draft = folder(`.${args.runId}.${crypto.randomUUID()}`);
    fs.mkdirSync(draft, { recursive: true, mode: 0o700 });
    fs.writeFileSync(path.join(draft, 'run.json'), JSON.stringify(run), { mode: 0o600 });
    fs.writeFileSync(path.join(draft, 'prompt'), prompt, { mode: 0o600 });
    fs.renameSync(draft, folder(run.runId));
    spawn(process.execPath, [...process.execArgv, '--', ...supervising(run.runId)],
      { detached: true, stdio: 'ignore', cwd: ROOT }).unref();
    return run;
  },

  list: () => ({
    runs: all().slice(0, args.limit).map(run => ({
      ...run, result: null, denials: run.denials.map(({ tool }) => ({ tool, input: null })),
    })),
  }),

  get: one,

  cancel() {
    const run = one();
    if (!ended(run)) fs.writeFileSync(folder(run.runId, 'cancel'), '', { mode: 0o600 });
    return run;
  },

  /** Oldest first, as every other log here. */
  logs() {
    const lines = [];
    for (const run of all()) {
      if (lines.length >= args.tail) break;
      const add = (ts, level, msg) => lines.push({ ts, level, source: 'run', msg: `${run.runId} ${msg}` });
      const flat = text => cut(text.replace(/\s+/g, ' ').trim(), 500);
      const end = run.endedAt ?? run.startedAt ?? run.createdAt;
      if (!run.startedAt) add(run.createdAt, 'info', `queued: ${flat(run.prompt)}`);
      else add(run.startedAt, 'info', `started, ${run.permissionMode}: ${flat(run.prompt)}`);
      (read(folder(run.runId, 'stderr')) ?? '').split('\n').filter(line => line.trim()).slice(-20)
        .forEach(line => add(end, 'warn', flat(line)));
      run.denials.forEach(({ tool, input }) => add(end, 'warn', `was not allowed to use ${tool}: ${flat(input)}`));
      if (ended(run)) {
        const took = run.startedAt && run.endedAt ? ` after ${Math.round((run.endedAt - run.startedAt) / 1000)} s` : '';
        add(end, run.status === 'ok' || run.status === 'cancelled' ? 'info' : 'error',
          `${run.status}${took}${run.error || run.result ? ': ' + flat(run.error ?? run.result) : ''}`);
      }
    }
    // the sort is stable, so what one run said at its end stays in the order it was added
    return { lines: lines.sort((a, b) => a.ts - b.ts).slice(-args.tail) };
  },
};

if (operation === 'supervise') supervise();
else reply(() => {
  if (!fs.existsSync(path.join(ROOT, 'settings.json'))) refuse('missing', `unknown agent profile: ${path.basename(ROOT)}`);
  return operations[operation]();
});
