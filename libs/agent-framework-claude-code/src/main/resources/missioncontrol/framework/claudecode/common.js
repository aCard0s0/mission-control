// Goes in front of files.js and runs.js. Either is run inside the container as
// `node -e <both> -- <operation> <folder> <arguments as JSON>`, and prints one JSON object: the
// answer, or { refused: 'missing' | 'conflict' | 'invalid', message }.
const fs = require('fs'), path = require('path'), crypto = require('crypto');
const [operation, ROOT, json] = process.argv.slice(1);
const args = JSON.parse(json);

class Refused extends Error {
  constructor(kind, message) { super(message); this.kind = kind; }
}
const refuse = (kind, message) => { throw new Refused(kind, message); };

const gone = e => e.code === 'ENOENT' || e.code === 'ENOTDIR';

/** The body of a call. The daemon never closes this stream, so it is read by its length. */
const stdin = length => {
  const body = Buffer.alloc(length);
  let have = 0;
  while (have < length) {
    try {
      const read = fs.readSync(0, body, have, length - have, null);
      if (read === 0) throw new Error('the content ended early');
      have += read;
    } catch (e) { if (e.code !== 'EAGAIN') throw e; }
  }
  return body;
};

const reply = work => {
  let answer;
  try {
    answer = work();
  } catch (e) {
    if (e instanceof Refused) answer = { refused: e.kind, message: e.message };
    else if (gone(e)) answer = { refused: 'missing', message: `${args.path ?? args.runId ?? ROOT} does not exist` };
    else if (e.code) answer = { refused: 'invalid', message: `${args.path ?? args.runId ?? ROOT}: ${e.code}` };
    else throw e;
  }
  process.stdout.write(JSON.stringify(answer), () => process.exit(0));
};
