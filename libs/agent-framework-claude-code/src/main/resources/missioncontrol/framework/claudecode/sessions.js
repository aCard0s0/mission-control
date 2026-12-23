// Reads Claude Code's transcripts: <projects>/<working dir>/<session id>.jsonl, one JSON record
// per line. Run inside the container as `node -e <this file> -- <mode> <projects dir> …`.
//
// The format is internal to Claude Code and changes between releases, so a record or a block
// this does not know is skipped, never an error.
const fs = require('fs'), path = require('path');
const [mode, root, ...args] = process.argv.slice(1);

const entries = dir => {
  try { return fs.readdirSync(dir, { withFileTypes: true }); }
  catch (e) { if (e.code === 'ENOENT') return []; throw e; }
};
// a subagent's transcript sits deeper, in <session id>/, and is not a conversation of its own
const sessions = () => entries(root).filter(d => d.isDirectory()).flatMap(d =>
  entries(path.join(root, d.name)).filter(f => f.isFile() && f.name.endsWith('.jsonl'))
    .map(f => ({ id: f.name.slice(0, -6), ref: d.name + '/' + f.name })));
const lines = ref => fs.readFileSync(path.join(root, ref), 'utf8').split('\n').filter(Boolean);
const parse = line => { try { return JSON.parse(line); } catch { return null; } };
const records = ref => lines(ref).map(parse).filter(r => r && typeof r === 'object');

const text = content => typeof content === 'string' ? content
  : Array.isArray(content) ? content.filter(b => b?.type === 'text').map(b => b.text).join('\n') : '';

/** One record as the rows the viewer shows; a tool's result is a row of its own. */
const rows = r => {
  if ((r.type !== 'user' && r.type !== 'assistant') || r.isSidechain || r.isMeta || !r.message) return [];
  const ts = Date.parse(r.timestamp) || 0, content = r.message.content;
  const blocks = Array.isArray(content) ? content : [];
  const out = blocks.filter(b => b?.type === 'tool_result')
    .map(b => ({ role: 'tool', content: text(b.content), toolName: null, toolCalls: null, reasoning: null, ts }));
  const calls = blocks.filter(b => b?.type === 'tool_use').map(b => ({ name: b.name, input: b.input }));
  const reasoning = blocks.filter(b => b?.type === 'thinking').map(b => b.thinking).filter(Boolean).join('\n');
  const said = text(content);
  if (said || calls.length || reasoning) {
    out.push({ role: r.type, content: said, toolName: calls.length === 1 ? calls[0].name : null,
      toolCalls: calls.length ? JSON.stringify(calls) : null, reasoning: reasoning || null, ts });
  }
  return out;
};

// a title that is not text is one of tomorrow's records: stepped over, like any other
const last = (all, type, key) =>
  all.findLast(r => r.type === type && typeof r[key] === 'string' && r[key])?.[key];
const summary = s => {
  const all = records(s.ref), said = all.flatMap(rows);
  const title = last(all, 'custom-title', 'customTitle') || last(all, 'ai-title', 'aiTitle')
    || last(all, 'summary', 'summary') || said.find(m => m.role === 'user')?.content || '';
  return { id: s.id, title: title.trim().split('\n')[0].slice(0, 120),
    platform: all.find(r => r.entrypoint)?.entrypoint || 'cli',
    startedAt: Date.parse(all.find(r => r.timestamp)?.timestamp) || 0, messages: said.length };
};

const modes = {
  // newest activity first; only the page asked for is parsed
  list(limit, offset) {
    const all = sessions().map(s => ({ ...s, at: fs.statSync(path.join(root, s.ref)).mtimeMs }))
      .sort((a, b) => b.at - a.at || a.id.localeCompare(b.id));
    return { total: all.length, rows: all.slice(+offset, +offset + +limit).map(summary) };
  },
  refs: () => sessions().map(s => s.ref).sort(),
  read(id) {
    const found = sessions().find(s => s.id === id);
    return found ? records(found.ref).flatMap(rows).slice(-4000) : [];
  },
  // a backup: every record as it is, and a line that is not JSON as text rather than dropped
  raw: (profile, ref) => ({ type: 'session', profile,
    session: { id: path.basename(ref, '.jsonl'), project: path.dirname(ref) },
    messages: lines(ref).map(l => parse(l) ?? { unparsed: l }) }),
};
process.stdout.write(JSON.stringify(modes[mode](...args)));
