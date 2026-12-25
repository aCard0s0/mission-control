// Connects to one of an agent's MCP servers the way the agent would, and lists its tools. Run
// inside the container as `node -e <this file> -- <.claude.json> <server name> <timeout ms>`: it
// is the container's network that has to reach the server, and the server's headers and
// environment are read here so that they never leave it.
//
// Prints one JSON object: { tools: [name], error, latencyMs }.
const fs = require('fs');
const { spawn } = require('child_process');
const [state, name, timeout] = process.argv.slice(1);
const deadline = Date.now() + Number(timeout);

const INITIALIZE = {
  protocolVersion: '2025-06-18', capabilities: {},
  clientInfo: { name: 'mission-control', version: '1' },
};
const MAX_PAGES = 20;

/** Claude Code's own rule: ${NAME} and ${NAME:-fallback}, from the environment. */
const expand = value => typeof value !== 'string' ? value : value.replace(
  /\$\{([A-Za-z_]\w*)(?::-([^}]*))?\}/g, (all, key, fallback) => process.env[key] ?? fallback ?? all);
const expandAll = values => Object.fromEntries(
  Object.entries(values ?? {}).map(([key, value]) => [key, String(expand(value))]));

const server = JSON.parse(fs.readFileSync(state, 'utf8')).mcpServers[name];
const headers = expandAll(server.headers), env = expandAll(server.env);

/** What went wrong, without the values it went wrong with: servers and libraries quote both. */
const scrub = text => {
  let clean = String(text);
  for (const value of [...Object.values(headers), ...Object.values(env)]) {
    // for "Bearer abc" the token alone too; anything this short is a flag or a port
    for (const secret of [value.trim(), value.trim().split(/\s+/).at(-1)]) {
      if (secret.length >= 8) clean = clean.replaceAll(secret, '...');
    }
  }
  return clean.replace(/\s+/g, ' ').trim().slice(0, 300);
};

const left = () => Math.max(1, deadline - Date.now());
const timed = promise => Promise.race([promise, new Promise((_, no) =>
  setTimeout(() => no(new Error(`no answer within ${timeout} ms`)), left()).unref())]);

/** The JSON-RPC messages in a text/event-stream body, as they arrive. */
async function* events(body) {
  const decoder = new TextDecoder();
  let buffer = '';
  for await (const chunk of body) {
    buffer += decoder.decode(chunk, { stream: true });
    const parts = buffer.split(/\r?\n\r?\n/);
    buffer = parts.pop();
    for (const part of parts) {
      const field = key => part.split(/\r?\n/).filter(l => l.startsWith(key + ':'))
        .map(l => l.slice(key.length + 1).replace(/^ /, '')).join('\n');
      yield { event: field('event') || 'message', data: field('data') };
    }
  }
}

const refused = status => {
  if (status !== 401 && status !== 403) return new Error(`the server answered HTTP ${status}`);
  return new Error(Object.keys(headers).some(h => h.toLowerCase() === 'authorization')
    ? `the server refused the configured credentials (HTTP ${status})`
    : `the server needs a sign-in (HTTP ${status}): configure a header, or run /mcp in the agent's session`);
};

/** Streamable HTTP: every message is a POST, answered as JSON or as a short event stream. */
function http(url) {
  let session = null, protocol = null;
  return {
    async send(message) {
      const response = await fetch(url, {
        method: 'POST', signal: AbortSignal.timeout(left()), body: JSON.stringify(message),
        headers: { ...headers, 'Content-Type': 'application/json',
          Accept: 'application/json, text/event-stream',
          ...(session && { 'Mcp-Session-Id': session }),
          ...(protocol && { 'MCP-Protocol-Version': protocol }) },
      });
      if (!response.ok) throw refused(response.status);
      session = response.headers.get('mcp-session-id') ?? session;
      if (message.id === undefined) return null;
      const type = response.headers.get('content-type') ?? '';
      if (!type.includes('text/event-stream')) return JSON.parse(await response.text());
      for await (const { data } of events(response.body)) {
        const reply = data && JSON.parse(data);
        if (reply?.id === message.id) return reply;
      }
      throw new Error('the server closed the stream without an answer');
    },
    ready(version) { protocol = version; },
    close() {
      if (session) return fetch(url, { method: 'DELETE', signal: AbortSignal.timeout(2000),
        headers: { ...headers, 'Mcp-Session-Id': session } }).catch(() => {});
    },
  };
}

/** Replies that come back on one stream, whoever is waiting for them. */
function inbox() {
  const waiting = new Map();
  let broken = null;
  return {
    wait: id => broken ? Promise.reject(broken)
      : new Promise((yes, no) => waiting.set(id, { yes, no })),
    take(message) { waiting.get(message?.id)?.yes(message); },
    fail(error) { broken = error; for (const { no } of waiting.values()) no(error); },
  };
}

/** The older HTTP form: one long GET carries the answers, and says where to POST. */
async function sse(url) {
  const abort = new AbortController();
  const response = await timed(fetch(url, {
    headers: { ...headers, Accept: 'text/event-stream' }, signal: abort.signal }));
  if (!response.ok) throw refused(response.status);
  const box = inbox();
  let found;
  const endpoint = new Promise(yes => { found = yes; });
  const closed = (async () => {
    for await (const { event, data } of events(response.body)) {
      if (event === 'endpoint') found(new URL(data, url));
      else if (data) box.take(JSON.parse(data));
    }
    throw new Error('the server closed the stream');
  })();
  closed.catch(box.fail);
  const target = await timed(Promise.race([endpoint, closed]));
  // the server names this address, and it is about to be sent the agent's headers
  if (target.origin !== new URL(url).origin) throw new Error('the server names an endpoint on another host');
  return {
    async send(message) {
      const reply = message.id === undefined ? null : box.wait(message.id);
      reply?.catch(() => {});
      const posted = await fetch(target, { method: 'POST', body: JSON.stringify(message),
        signal: AbortSignal.timeout(left()), headers: { ...headers, 'Content-Type': 'application/json' } });
      if (!posted.ok) throw refused(posted.status);
      return reply;
    },
    ready() {},
    close() { abort.abort(); },
  };
}

function stdio() {
  const child = spawn(expand(server.command), (server.args ?? []).map(expand),
    { env: { ...process.env, ...env }, stdio: ['pipe', 'pipe', 'pipe'], detached: true });
  const box = inbox();
  let out = '', said = '';
  child.stdout.on('data', chunk => {
    out += chunk;
    const lines = out.split('\n');
    out = lines.pop();
    for (const line of lines) {
      // a server that logs to stdout breaks the protocol; Claude Code skips the line as well
      try { box.take(JSON.parse(line)); } catch { said = line; }
    }
  });
  child.stderr.on('data', chunk => { said = (said + chunk).slice(-1000); });
  child.stdin.on('error', () => {});
  child.on('error', error => box.fail(new Error(`could not start ${server.command}: ${error.code ?? error.message}`)));
  child.on('exit', code => box.fail(new Error(
    `the command exited with ${code ?? 'a signal'}${said.trim() ? `: ${said.trim().split('\n').at(-1)}` : ''}`)));
  return {
    send(message) {
      const reply = message.id === undefined ? null : box.wait(message.id);
      child.stdin.write(JSON.stringify(message) + '\n');
      return reply;
    },
    ready() {},
    // npx and uvx are parents of the real server, so the whole group goes
    close() { try { process.kill(-child.pid, 'SIGKILL'); } catch { /* already gone */ } },
  };
}

(async () => {
  const start = Date.now();
  let connection, result;
  try {
    connection = server.command ? stdio()
      : server.type === 'sse' ? await sse(expand(server.url)) : http(expand(server.url));
    let id = 0;
    const ask = async (method, params) => {
      const reply = await timed(connection.send({ jsonrpc: '2.0', id: ++id, method, params }));
      if (reply.error) throw new Error(reply.error.message ?? `${method} was refused`);
      return reply.result ?? {};
    };
    const hello = await ask('initialize', INITIALIZE);
    const latencyMs = Date.now() - start;
    connection.ready(hello.protocolVersion);
    await timed(connection.send({ jsonrpc: '2.0', method: 'notifications/initialized' }));
    const tools = [];
    // a server need not offer tools, and one that does not may refuse to be asked
    let cursor, pages = 0;
    while (hello.capabilities?.tools && pages++ < MAX_PAGES) {
      const page = await ask('tools/list', cursor ? { cursor } : {});
      tools.push(...(page.tools ?? []).map(tool => String(tool.name)));
      cursor = page.nextCursor;
      if (!cursor) break;
    }
    result = { tools, error: null, latencyMs };
  } catch (error) {
    const cause = error.cause?.code ?? error.cause?.message;
    const text = error.name === 'TimeoutError' ? `no answer within ${timeout} ms`
      : cause ? `${error.message}: ${cause}` : error.message;
    result = { tools: [], error: scrub(text) || 'MCP handshake failed', latencyMs: null };
  }
  await connection?.close();
  process.stdout.write(JSON.stringify(result), () => process.exit(0));
})();
