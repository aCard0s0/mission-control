// Reads and changes files below one folder, ROOT. What a write puts in the file arrives on stdin.

const MAX_ENTRIES = 1000;

// Where Claude Code, and the projects agents work on, keep credentials. By the start of the name:
// Claude Code writes numbered copies of its own files, and .env has a variant per environment.
const CREDENTIALS = /^\.(credentials\.json|claude\.json|env|api-key)/i;

const lstat = file => { try { return fs.lstatSync(file); } catch (e) { if (gone(e)) return null; throw e; } };
const below = (base, file) => file === base || file.startsWith(base + path.sep);
const octal = stat => '0' + (stat.mode & 0o777).toString(8).padStart(3, '0');
const shown = file => path.join(ROOT, path.relative(base, file));

const vet = (base, file, asked) => {
  if (!below(base, file)) refuse('invalid', `${asked} is outside ${ROOT}`);
  const name = path.relative(base, file).split(path.sep).find(part => CREDENTIALS.test(part));
  if (name) refuse('invalid', `${asked}: ${name} holds credentials and is not served`);
};

const spelled = asked => {
  if (asked.includes('\0')) refuse('invalid', 'a path may not contain a NUL character');
  const file = path.resolve(ROOT, asked);
  vet(ROOT, file, asked);
  return file;
};

/**
 * Where a path really leads, after every symbolic link in it, or a refusal. The part that does
 * not exist yet is taken as it is spelled: there is no link in it to follow.
 *
 * ponytail: an agent runs as this same user and could swap a folder for a link between this check
 * and the use. It gains nothing by that: whatever this script can read, the agent can read itself.
 */
const resolve = asked => {
  const file = spelled(asked);
  let existing = file;
  while (!lstat(existing)) existing = path.dirname(existing);
  let real;
  try { real = fs.realpathSync(existing); } catch (e) {
    refuse('invalid', `${asked} goes through a broken symbolic link`);
  }
  const target = path.join(real, path.relative(existing, file));
  vet(base, target, asked);
  return target;
};

/**
 * What a path names, for the operations that take it away or put something in its place: a link
 * is itself then, and only the folder around it is resolved.
 */
const entry = asked => {
  const file = spelled(asked);
  if (file === ROOT) return base;
  return path.join(resolve(path.dirname(file)), path.basename(file));
};

const existing = (asked, find = resolve) => {
  const file = find(asked);
  return { file, stat: lstat(file) ?? refuse('missing', `${asked} does not exist`) };
};

const regular = asked => {
  const found = existing(asked);
  // opening a named pipe would wait for a writer
  if (!found.stat.isFile()) refuse('invalid', `${asked} is not a regular file`);
  return found;
};

const sha256 = file => {
  const hash = crypto.createHash('sha256'), buffer = Buffer.alloc(1 << 20);
  const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW);
  try {
    for (let read; (read = fs.readSync(fd, buffer)) > 0;) hash.update(buffer.subarray(0, read));
  } finally { fs.closeSync(fd); }
  return hash.digest('hex');
};

const described = file => {
  const stat = fs.lstatSync(file);
  return { path: shown(file), size: stat.size, sha256: stat.isFile() ? sha256(file) : null, mode: octal(stat) };
};

/** A folder is moved and deleted with what is in it, so that is held to the same rule. */
const vetTree = (file, asked) => {
  for (const entry of fs.readdirSync(file, { withFileTypes: true })) {
    if (CREDENTIALS.test(entry.name)) {
      refuse('invalid', `${asked} contains ${entry.name}, which holds credentials`);
    }
    if (entry.isDirectory()) vetTree(path.join(file, entry.name), asked);
  }
};

const notRoot = (file, asked) => {
  if (file === base) refuse('invalid', `${asked || ROOT} is the shared folder itself`);
};

/** As text when these bytes are text. A character cut by the end of the range is left for the next. */
const encoded = (bytes, more) => {
  for (let cut = 0; cut <= (more ? 3 : 0) && cut < bytes.length; cut++) {
    const part = bytes.subarray(0, bytes.length - cut);
    try {
      const content = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(part);
      return { content, encoding: 'utf8', length: part.length };
    } catch { /* not at a character's end, or not text */ }
  }
  return bytes.length ? { content: bytes.toString('base64'), encoding: 'base64', length: bytes.length }
    : { content: '', encoding: 'utf8', length: 0 };
};

const operations = {
  list() {
    const { file, stat } = existing(args.path);
    if (!stat.isDirectory()) refuse('invalid', `${args.path} is not a folder`);
    const names = fs.readdirSync(file).sort();
    const entries = names.slice(0, MAX_ENTRIES).flatMap(name => {
      const entry = lstat(path.join(file, name));
      return entry ? [{ name, size: entry.size, mode: octal(entry), modifiedAt: Math.round(entry.mtimeMs),
        type: entry.isFile() ? 'file' : entry.isDirectory() ? 'dir' : entry.isSymbolicLink() ? 'link' : 'other' }] : [];
    });
    return { path: shown(file), entries, truncated: names.length > MAX_ENTRIES };
  },

  read() {
    const { file } = regular(args.path);
    const about = described(file);
    const bytes = Buffer.alloc(Math.max(0, Math.min(args.limit, about.size - args.offset)));
    const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW);
    let have = 0;
    try {
      for (let read; have < bytes.length
          && (read = fs.readSync(fd, bytes, have, bytes.length - have, args.offset + have)) > 0;) have += read;
    } finally { fs.closeSync(fd); }
    const part = encoded(bytes.subarray(0, have), args.offset + have < about.size);
    return { ...about, ...part, offset: args.offset, truncated: args.offset + part.length < about.size };
  },

  write() {
    const body = stdin(args.length);
    const file = resolve(args.path);
    notRoot(file, args.path);
    const before = lstat(file);
    if (before && !before.isFile()) refuse('invalid', `${args.path} is not a regular file`);
    if (args.ifSha256 && (!before || sha256(file) !== args.ifSha256)) {
      refuse('conflict', `${args.path} is not what it was when it was read: read it again`);
    }
    fs.mkdirSync(path.dirname(file), { recursive: true });
    const temporary = path.join(path.dirname(file), `.mission-control.${crypto.randomUUID()}`);
    const mode = args.mode ? parseInt(args.mode, 8) : before ? before.mode & 0o777 : 0o644;
    try {
      fs.writeFileSync(temporary, body, { flag: 'wx', mode: 0o600 });
      fs.chmodSync(temporary, mode);   // the mode above goes through the umask, this one does not
      fs.renameSync(temporary, file);
    } catch (e) { fs.rmSync(temporary, { force: true }); throw e; }
    return described(file);
  },

  move() {
    const { file, stat } = existing(args.path, entry);
    notRoot(file, args.path);
    const target = entry(args.to);
    notRoot(target, args.to);
    if (stat.isDirectory()) vetTree(file, args.path);
    if (below(file, target)) refuse('invalid', `${args.path} cannot be moved into itself`);
    const there = lstat(target);
    if (there && !args.overwrite) refuse('conflict', `${args.to} exists already`);
    // rename() would replace an empty folder with a folder, and refuse every other mix
    if (there?.isDirectory()) refuse('conflict', `${args.to} is a folder, which a move does not replace`);
    fs.mkdirSync(path.dirname(target), { recursive: true });
    fs.renameSync(file, target);
    return described(target);
  },

  delete() {
    const { file, stat } = existing(args.path, entry);
    notRoot(file, args.path);
    if (stat.isDirectory()) {
      vetTree(file, args.path);
      if (!args.recursive && fs.readdirSync(file).length) {
        refuse('conflict', `${args.path} is a folder with files in it: send recursive=true to delete them`);
      }
      fs.rmSync(file, { recursive: true });
    } else fs.unlinkSync(file);
    return {};
  },
};

let base;
reply(() => {
  // a folder that agents can write is only a boundary while it is not a way out itself
  if (lstat(ROOT)?.isSymbolicLink()) refuse('invalid', `${ROOT} is a symbolic link`);
  if (operation === 'write') fs.mkdirSync(ROOT, { recursive: true });
  if (!lstat(ROOT)) refuse('missing', `${ROOT} does not exist`);
  base = fs.realpathSync(ROOT);
  return operations[operation]();
});
