'use strict';
// 终端底层：字符宽度（中日韩/emoji 占两格）、按宽度折行、颜色、
// 简版 Markdown，以及「底部实时区」——滚动区只追加，实时区原地重绘。

const rgb = (r, g, b) => (s) => `\x1b[38;2;${r};${g};${b}m${s}\x1b[39m`;
const C = {
  claude: rgb(215, 119, 87),
  codex: rgb(122, 162, 247),
  dim: rgb(136, 136, 136),
  faint: rgb(96, 96, 96),
  green: rgb(78, 186, 101),
  red: rgb(255, 107, 128),
  yellow: rgb(255, 193, 7),
  code: rgb(177, 185, 249),
  white: rgb(235, 235, 235),
  bold: (s) => `\x1b[1m${s}\x1b[22m`,
  italic: (s) => `\x1b[3m${s}\x1b[23m`,
  inverse: (s) => `\x1b[7m${s}\x1b[27m`,
  underline: (s) => `\x1b[4m${s}\x1b[24m`,
  strike: (s) => `\x1b[9m${s}\x1b[29m`,
};

const ANSI_RE = /\x1b\[[0-9;?]*[A-Za-z]/g;
const strip = (s) => String(s).replace(ANSI_RE, '');

const WIDE_SYM = new Set();
for (const r of '0x231a-0x231b 0x2329-0x232a 0x23e9-0x23ec 0x23f0 0x23f3 0x25fd-0x25fe 0x2614-0x2615 0x2648-0x2653 0x267f 0x2693 0x26a1 0x26aa-0x26ab 0x26bd-0x26be 0x26c4-0x26c5 0x26ce 0x26d4 0x26ea 0x26f2-0x26f3 0x26f5 0x26fa 0x26fd 0x2705 0x270a-0x270b 0x2728 0x274c 0x274e 0x2753-0x2755 0x2757 0x2795-0x2797 0x27b0 0x27bf 0x2b1b-0x2b1c 0x2b50 0x2b55'.split(' ')) {
  const [a, b = a] = r.split('-').map(Number);
  for (let c = a; c <= b; c++) WIDE_SYM.add(c);
}
function charWidth(cp) {
  if (cp < 32 || (cp >= 0x7f && cp < 0xa0)) return 0;
  if ((cp >= 0x300 && cp <= 0x36f) || (cp >= 0x200b && cp <= 0x200f) || (cp >= 0xfe00 && cp <= 0xfe0f)
    || (cp >= 0x20d0 && cp <= 0x20ff) || cp === 0x200d || (cp >= 0x1f3fb && cp <= 0x1f3ff)) return 0;
  if ((cp >= 0x1100 && cp <= 0x115f) || (cp >= 0x2e80 && cp <= 0x303e) || (cp >= 0x3041 && cp <= 0x33ff)
    || (cp >= 0x3400 && cp <= 0x4dbf) || (cp >= 0x4e00 && cp <= 0x9fff) || (cp >= 0xa000 && cp <= 0xa4cf)
    || (cp >= 0xac00 && cp <= 0xd7a3) || (cp >= 0xf900 && cp <= 0xfaff) || (cp >= 0xfe30 && cp <= 0xfe4f)
    || (cp >= 0xff00 && cp <= 0xff60) || (cp >= 0xffe0 && cp <= 0xffe6) || (cp >= 0x1f300 && cp <= 0x1f64f)
    || (cp >= 0x1f900 && cp <= 0x1f9ff) || (cp >= 0x1f680 && cp <= 0x1f6ff) || (cp >= 0x20000 && cp <= 0x3fffd)
    || (cp >= 0x1f200 && cp <= 0x1f2ff) || (cp >= 0x1f7e0 && cp <= 0x1f7eb) || (cp >= 0x1fa70 && cp <= 0x1faff)
    || (cp >= 0x1f191 && cp <= 0x1f19a) || cp === 0x1f004 || cp === 0x1f0cf || cp === 0x1f18e) return 2;
  // 0x2300–0x2bff 里 Unicode 标为宽字符的 emoji（✅ ❌ ⭐ ⚡ ⌛ …）
  if (cp >= 0x231a && cp <= 0x2b55 && WIDE_SYM.has(cp)) return 2;
  return 1;
}
function width(s) {
  let w = 0;
  for (const ch of strip(s)) w += charWidth(ch.codePointAt(0));
  return w;
}
/** 截到 max 宽，超出加 …。
 *  带颜色的串（状态栏、列表项、页头都是）要整段跳过转义序列：原来逐字符数宽度，
 *  把 `\x1b[38;2;…m` 的参数字符也当可见字符计数、还可能从序列中间截断——
 *  窄屏（手机竖屏）上状态栏/列表变成一串乱码，颜色还漏到后面的行。
 *  截断时补一个 SGR 复位：被截掉的关闭序列不补，颜色会染到省略号之后。 */
function trunc(s, max) {
  s = String(s);
  if (width(s) <= max) return s;
  let w = 0, out = '', styled = false;
  outer:
  for (const part of s.split(/(\x1b\[[0-9;?]*[A-Za-z])/)) {
    if (part.startsWith('\x1b[')) { out += part; styled = true; continue; }
    for (const ch of part) {
      const cw = charWidth(ch.codePointAt(0));
      if (w + cw > max - 1) break outer;
      out += ch; w += cw;
    }
  }
  return out + (styled ? '\x1b[0m' : '') + '…';
}
const pad = (s, n) => s + ' '.repeat(Math.max(0, n - width(s)));

/**
 * 带样式片段的折行：segs = [{t, f}]（f 为样式函数，可空）。
 * 拉丁文按词换行（词太长才硬断），中文按字；hard 为真时按宽度硬断（代码）。返回已上色的行。
 */
const CLOSE_PUNCT = new Set([...'。，、！？；：）」』”’》〉】…—,.!?;:)]}']);
function wrapSegs(segs, max, firstPrefix = '', restPrefix = '', hard = false) {
  const chars = [];
  for (const sg of segs) for (const ch of sg.t) chars.push({ ch, f: sg.f, w: charWidth(ch.codePointAt(0)) });
  const lines = [];
  let i = 0, first = true;
  while (true) {
    const prefix = first ? firstPrefix : restPrefix;
    const room = Math.max(4, max - width(prefix));
    let w = 0, j = i;
    while (j < chars.length && w + chars[j].w <= room) w += chars[j++].w;
    if (!hard && j < chars.length) {
      // 行首不放中文收尾标点：把上一字一起带到下一行
      if (j - i > 2 && CLOSE_PUNCT.has(chars[j].ch)) j--;
      // 拉丁词被截断：退到词首（空格后或中英文交界）。词首在行的前半段时，只有这个词整个放得进一行才退（长网址之类照样硬断，免得一行太短）
      const latin = (k) => chars[k].w === 1 && chars[k].ch !== ' ';
      if (latin(j) && latin(j - 1)) {
        let k = j - 1;
        while (k > i && latin(k - 1)) k--;
        let e = j, ww = 0;
        while (e < chars.length && latin(e)) e++;
        for (let x = k; x < e; x++) ww += chars[x].w;
        const before = chars.slice(i, k).reduce((a, c) => a + c.w, 0);
        if (k > i && (before > room / 2 || ww <= room)) j = k;
      }
    }
    lines.push(prefix + paint(chars.slice(i, j)));
    i = j;
    first = false;
    if (i >= chars.length) break;
    if (!hard && chars[i].ch === ' ') i++;
  }
  return lines;
}
function paint(chars) {
  let out = '', cur = null, buf = '';
  for (const c of chars) {
    if (c.f !== cur) { out += cur ? cur(buf) : buf; buf = ''; cur = c.f; }
    buf += c.ch;
  }
  return out + (cur ? cur(buf) : buf);
}
const wrap = (text, max, f, firstPrefix = '', restPrefix = firstPrefix) =>
  wrapSegs([{ t: String(text), f }], max, firstPrefix, restPrefix);

// ---- 简版 Markdown：一行一行渲染（流式时逐行提交），代码块/表格状态跨行保留 ----
// 状态 st：{ code: {ch,len,lang,indent,hlBlock} | null, table: {rows,first,rest} | null }。
// 表格要整张拿到才能定列宽：表格行先攒着，遇到非表格行或 mdEnd 时一起排版。

const compose = (base, f) => (base ? (s) => f(base(s)) : f);
const INLINE_RE = new RegExp([
  /\\([\\`*_{}\[\]()#+\-.!|~<>])/.source,                          // 1 转义
  /(`+)(.+?)\2(?!`)/.source,                                         // 2,3 行内代码
  /\*\*\*(?=\S)(.+?)\*\*\*/.source,                                  // 4 粗斜体
  /\*\*(?=\S)(.+?)\*\*/.source,                                      // 5 粗体
  /(?<![\w])__(?=\S)(.+?)__(?![\w])/.source,                         // 6
  /~~(?=\S)(.+?)~~/.source,                                          // 7 删除线
  /(?<![\w*\\])\*(?![\s*])(.+?)(?<![\s\\])\*(?![\w*])/.source,       // 8 斜体
  /(?<![\w\\])_(?![\s_])(.+?)(?<!\s)_(?![\w])/.source,               // 9
  /(!?)\[([^\]]*)\]\(([^)\s]+)(?:\s+"[^"]*")?\)/.source,             // 10,11,12 链接/图片
  /<(https?:\/\/[^>\s]+)>/.source,                                   // 13 自动链接
].join('|'), 'g');
function inlineSegs(line, base) {
  const segs = [];
  let last = 0, m;
  const re = new RegExp(INLINE_RE.source, 'g');
  while ((m = re.exec(line))) {
    if (m.index > last) segs.push({ t: line.slice(last, m.index), f: base });
    if (m[1] != null) segs.push({ t: m[1], f: base });
    else if (m[3] != null) { const t = m[3].length > 2 && /^ .* $/.test(m[3]) ? m[3].slice(1, -1) : m[3]; segs.push({ t, f: C.code }); }
    else if (m[4] != null) segs.push(...inlineSegs(m[4], compose(base, (s) => C.bold(C.italic(s)))));
    else if (m[5] != null || m[6] != null) segs.push(...inlineSegs(m[5] != null ? m[5] : m[6], compose(base, C.bold)));
    else if (m[7] != null) segs.push(...inlineSegs(m[7], compose(base, C.strike)));
    else if (m[8] != null || m[9] != null) segs.push(...inlineSegs(m[8] != null ? m[8] : m[9], compose(base, C.italic)));
    else if (m[11] != null) {
      const [img, text, url] = [m[10], m[11], m[12]];
      if (img) segs.push({ t: `[图片${text ? '：' + text : ''}]`, f: C.dim }, { t: ` (${url})`, f: C.faint });
      else if (!text || text === url || text === url.replace(/^\w+:\/\//, '')) segs.push({ t: url, f: compose(base, C.underline) });
      else segs.push(...inlineSegs(text, compose(base, C.underline)), { t: ` (${url})`, f: C.dim });
    } else segs.push({ t: m[13], f: compose(base, C.underline) });
    last = re.lastIndex;
  }
  if (last < line.length) segs.push({ t: line.slice(last), f: base });
  return segs;
}
const segsWidth = (segs) => segs.reduce((w, s) => w + width(s.t), 0);

// ---- 代码高亮（按行，只认常见语言；不认识的语言整块一个颜色） ----
const HL = { kw: rgb(199, 146, 234), str: rgb(195, 232, 141), num: rgb(247, 140, 108), fn: rgb(130, 170, 255),
  key: rgb(137, 221, 255), vr: rgb(255, 203, 107), com: (s) => C.faint(C.italic(s)) };
const words = (s) => new Set(s.split(/\s+/));
const LANGS = {
  js: { kw: words('break case catch class const continue debugger default delete do else export extends finally for from function if import in instanceof let new of return static super switch this throw try typeof var void while with yield async await null undefined true false interface type enum implements private public protected readonly as require module'),
    line: ['//'], block: true, quotes: '"\'`' },
  py: { kw: words('and as assert async await break class continue def del elif else except finally for from global if import in is lambda nonlocal not or pass raise return try while with yield None True False self match case'),
    line: ['#'], quotes: '"\'' },
  sh: { kw: words('if then else elif fi case esac for while until do done in function return local export readonly declare set unset shift exit break continue source alias sudo'),
    line: ['#'], quotes: '"\'', sh: true },
  c: { kw: words('abstract as auto bool break byte case catch chan char class companion const continue data default defer do double else enum extends false final finally float fn for fun func go goto if impl implements import in inline int interface internal is lateinit let long loop map match mod mut namespace new nil null object open override package private protected pub public range return sealed select self Self short sizeof static string struct super suspend switch template this throw throws true try type typedef typename uint union unsigned use using val var virtual void when where while'),
    line: ['//'], block: true, quotes: '"\'', charQuote: true },
  sql: { kw: words('select from where and or not insert into values update set delete create table index view drop alter add column join left right inner outer full cross on group by order having limit offset as null is in like between exists distinct union all primary key foreign references default case when then else end asc desc count sum avg min max with if'),
    line: ['--'], block: true, quotes: '"\'', ci: true },
  json: { kw: words('true false null'), line: [], quotes: '"', json: true },
  conf: { kw: words('true false null yes no on off'), line: ['#'], quotes: '"\'', conf: true },
};
const LANG_ALIAS = {};
for (const [g, names] of Object.entries({
  js: 'js javascript ts typescript jsx tsx mjs cjs node vue',
  py: 'py python python3 py3 ipython',
  sh: 'sh bash zsh shell console shellsession terminal fish ksh dockerfile docker makefile make',
  c: 'c h cpp c++ cc cxx hpp cs csharp java kotlin kt kts groovy gradle go golang rust rs swift dart scala php objc objective-c',
  sql: 'sql mysql postgresql psql sqlite plsql',
  json: 'json jsonc json5 jsonl',
  conf: 'yaml yml toml ini conf cfg properties env dotenv nginx',
  diff: 'diff patch',
})) for (const n of names.split(' ')) LANG_ALIAS[n] = g;

function hlLine(line, lang, st) {
  if (lang === 'diff') {
    const f = /^(\+\+\+|---)( |$)/.test(line) || /^(diff|index) /.test(line) ? (s) => C.bold(C.dim(s))
      : line[0] === '+' ? C.green : line[0] === '-' ? C.red : line.startsWith('@@') ? HL.key : C.code;
    return [{ t: line, f }];
  }
  const L = LANGS[lang];
  if (!L) return [{ t: line, f: C.code }];
  const segs = [];
  let plain = '';
  const push = (t, f) => { if (plain) { segs.push({ t: plain, f: C.code }); plain = ''; } if (t) segs.push({ t, f }); };
  let i = 0;
  if (st.hlBlock) {
    const e = line.indexOf('*/');
    if (e < 0) return [{ t: line, f: HL.com }];
    push(line.slice(0, e + 2), HL.com); i = e + 2; st.hlBlock = false;
  }
  if (L.conf) {
    const k = /^(\s*(?:-\s+)?)([\w.\-"' ]*?[\w"'])(\s*[:=])(?=\s|$)/.exec(line.slice(i)) || /^(\s*)(\[[^\]]+\])/.exec(line.slice(i));
    if (k && i === 0) { plain += k[1]; push(k[2], HL.key); plain += k[3] || ''; i = k[0].length; }
  }
  while (i < line.length) {
    const ch = line[i], rest = line.slice(i), prev = i ? line[i - 1] : '';
    const com = L.line.find((mk) => rest.startsWith(mk));
    if (com && (!(L.sh || L.conf) || !prev || /\s/.test(prev))) { push(rest, HL.com); break; }
    if (L.block && rest.startsWith('/*')) {
      const e = line.indexOf('*/', i + 2);
      if (e < 0) { push(rest, HL.com); st.hlBlock = true; break; }
      push(line.slice(i, e + 2), HL.com); i = e + 2; continue;
    }
    if (L.quotes.includes(ch)) {
      let j = i + 1;
      while (j < line.length && line[j] !== ch) j += line[j] === '\\' && !(L.sh && ch === "'") ? 2 : 1;
      j = Math.min(line.length, j + 1);
      // C 系的单引号只当字符字面量（'a' '\n'），Rust 生命周期 'a 之类不算
      if (!(L.charQuote && ch === "'" && (j - i > 8 || line[j - 1] !== "'" || j - i < 3))) {
        const s = line.slice(i, j);
        push(s, L.json && /^\s*:/.test(line.slice(j)) ? HL.key : HL.str); i = j; continue;
      }
    }
    if (L.sh && ch === '$') {
      const m = /^\$(\{[^}]*\}|\w+|[@#?$!*\-0-9])/.exec(rest);
      if (m) { push(m[0], HL.vr); i += m[0].length; continue; }
    }
    if (/\d/.test(ch) && !/[\w$.]/.test(prev)) {
      const m = /^(0[xXbBoO][\da-fA-F_]+|\d[\d_]*(\.\d+)?([eE][+-]?\d+)?)[a-zA-Z]*/.exec(rest);
      push(m[0], HL.num); i += m[0].length; continue;
    }
    if (/[A-Za-z_$@]/.test(ch) && !/[\w$]/.test(prev)) {
      const w = /^[A-Za-z_$@][\w$]*/.exec(rest)[0];
      const after = line.slice(i + w.length);
      if (L.kw.has(L.ci ? w.toLowerCase() : w) && !(L.sh && /^[=\-.\/]/.test(after))) push(w, HL.kw);
      else if (w[0] === '@' && w.length > 1) push(w, HL.vr);
      else if (!L.sh && !L.conf && /^\s*\(/.test(after)) push(w, HL.fn);
      else plain += w;
      i += w.length; continue;
    }
    plain += ch; i++;
  }
  push('', null);
  return segs.length ? segs : [{ t: '', f: C.code }];
}

// ---- 表格 ----
function splitRow(line) {
  let s = line.trim();
  if (s.startsWith('|')) s = s.slice(1);
  if (s.endsWith('|') && !s.endsWith('\\|')) s = s.slice(0, -1);
  const cells = [];
  let cur = '', tick = 0;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (ch === '\\' && s[i + 1] === '|') { cur += '|'; i++; continue; }
    if (ch === '`') tick ^= 1;
    if (ch === '|' && !tick) { cells.push(cur.trim()); cur = ''; continue; }
    cur += ch;
  }
  cells.push(cur.trim());
  return cells;
}
const isSepRow = (r) => r.length > 0 && r.every((c) => /^:?-+:?$/.test(c)) && r.some((c) => c.length);
/** 一个单元格：<br> 分段，每段是一组片段 */
const cellParts = (text, base) => String(text || '').split(/<br\s*\/?>/i).map((p) => inlineSegs(p.trim(), base));
function alignPad(s, w, a) {
  const gap = Math.max(0, w - width(s));
  if (a === 'r') return ' '.repeat(gap) + s;
  if (a === 'c') return ' '.repeat(gap >> 1) + s + ' '.repeat(gap - (gap >> 1));
  return s + ' '.repeat(gap);
}
function renderTable(tb, max) {
  let rows = tb.rows;
  let head = null, align = [];
  if (rows.length >= 2 && isSepRow(rows[1])) {
    head = rows[0];
    align = rows[1].map((c) => (/^:-+:$/.test(c) ? 'c' : /-:$/.test(c) ? 'r' : 'l'));
    rows = rows.slice(2);
  }
  rows = rows.filter((r) => !isSepRow(r));
  const n = Math.max(head ? head.length : 0, ...rows.map((r) => r.length));
  const fill = (r) => Array.from({ length: n }, (_, i) => r[i] || '');
  const hcells = head ? fill(head).map((c) => cellParts(c, C.bold)) : null;
  const bcells = rows.map((r) => fill(r).map((c) => cellParts(c)));
  const all = hcells ? [hcells, ...bcells] : bcells;
  const nat = Array.from({ length: n }, (_, i) => Math.max(1, ...all.map((r) => Math.max(...r[i].map(segsWidth)))));
  const room = max - Math.max(width(tb.first), width(tb.rest));
  const over = 3 * n + 1;
  // 收窄：从最宽的列收，每列至少 8 格、且不截断 16 格以内的英文单词；这样还放不下就竖着排
  const wordW = Array.from({ length: n }, (_, i) => Math.max(...all.map((r) => Math.max(0, ...r[i].map((p) =>
    Math.max(0, ...p.map((sg) => sg.t).join('').split(/[\s\u3000-\u303f\uff00-\uffef\u4e00-\u9fff]+/).map(width)))))));
  const floor = nat.map((w, i) => Math.min(w, Math.max(8, Math.min(wordW[i], 16))));
  if (floor.reduce((a, b) => a + b, 0) + over > room) return stacked(tb, hcells, bcells, max);
  const ws = nat.slice();
  let total = ws.reduce((a, b) => a + b, 0);
  while (total + over > room) {
    let k = -1;
    for (let i = 0; i < n; i++) if (ws[i] > floor[i] && (k < 0 || ws[i] > ws[k])) k = i;
    ws[k]--; total--;
  }
  const B = C.dim;
  const rule = (l, m, r) => B(l + ws.map((w) => '─'.repeat(w + 2)).join(m) + r);
  const rowLines = (cells, isHead) => {
    const wrapped = cells.map((parts, i) => parts.flatMap((p) => wrapSegs(p, ws[i])));
    const h = Math.max(...wrapped.map((c) => c.length));
    const out = [];
    for (let k = 0; k < h; k++) {
      out.push(B('│ ') + wrapped.map((c, i) => alignPad(c[k] || '', ws[i], isHead ? (align[i] === 'r' ? 'r' : align[i] === 'c' ? 'c' : 'l') : align[i])).join(B(' │ ')) + B(' │'));
    }
    return out;
  };
  const body = bcells.map((r) => rowLines(r));
  const tall = body.some((r) => r.length > 1);
  const lines = [rule('┌', '┬', '┐')];
  if (hcells) { lines.push(...rowLines(hcells, true)); lines.push(rule('├', '┼', '┤')); }
  body.forEach((r, i) => { if (i && tall) lines.push(rule('├', '┼', '┤')); lines.push(...r); });
  lines.push(rule('└', '┴', '┘'));
  return lines.map((l, i) => (i ? tb.rest : tb.first) + l);
}
/** 屏幕太窄放不下：每行一条，「表头：值」竖着排 */
function stacked(tb, hcells, bcells, max) {
  const join = (parts) => parts.reduce((a, p, i) => (i ? a.concat({ t: ' ' }, p) : a.concat(p)), []);
  const out = [];
  let first = true;
  const emit = (segs, fp, rp) => { out.push(...wrapSegs(segs, max, (first ? tb.first : tb.rest) + fp, tb.rest + rp)); first = false; };
  if (!bcells.length && hcells) { emit(hcells.map(join).reduce((a, c, i) => (i ? a.concat({ t: ' · ', f: C.dim }, c) : c), []), '', ''); return out; }
  for (const r of bcells) {
    const cells = r.map(join);
    if (!hcells) { emit(cells.reduce((a, c, i) => (i ? a.concat({ t: ' · ', f: C.dim }, c) : c), []), '• ', '  '); continue; }
    emit(cells[0].map((s) => ({ t: s.t, f: compose(s.f, C.bold) })), '• ', '  ');
    for (let i = 1; i < cells.length; i++) {
      if (!segsWidth(cells[i])) continue;
      const label = join(hcells[i]).map((s) => s.t).join('');
      emit([{ t: (label || `列${i + 1}`) + '：', f: C.dim }, ...cells[i]], '  ', '    ');
    }
  }
  return out;
}
function flushTable(st, max) {
  if (!st.table) return [];
  const tb = st.table;
  st.table = null;
  return renderTable(tb, max);
}

/** 渲染一行，返回折好的行（firstPrefix/restPrefix 由调用方给）。表格行会被攒住、返回 []。 */
function mdLine(line, st, max, firstPrefix = '', restPrefix = firstPrefix) {
  if (st.code) {
    const cl = /^\s*(`{3,}|~{3,})\s*$/.exec(line);
    if (cl && cl[1][0] === st.code.ch && cl[1].length >= st.code.len) { st.code = null; return [firstPrefix + C.faint('└─')]; }
    let t = line.replace(/\t/g, '  ');
    if (st.code.indent) t = t.replace(new RegExp(`^ {0,${st.code.indent}}`), '');
    return wrapSegs(hlLine(t, st.code.lang, st.code), max, firstPrefix + C.faint('│ '), restPrefix + C.faint('│ '), true);
  }
  if (/^\s*\|.*\|\s*$/.test(line)) {
    if (!st.table) st.table = { rows: [], first: firstPrefix, rest: restPrefix };
    st.table.rows.push(splitRow(line));
    return [];
  }
  const out = flushTable(st, max);
  const fence = /^(\s*)(`{3,}|~{3,})\s*([^\s`]*)[^`]*$/.exec(line);
  if (fence) {
    const lang = fence[3].toLowerCase();
    st.code = { ch: fence[2][0], len: fence[2].length, lang: LANG_ALIAS[lang] || '', indent: fence[1].length, hlBlock: false };
    out.push(firstPrefix + C.faint('┌─' + (fence[3] ? ' ' + fence[3] : '')));
    return out;
  }
  out.push(...mdPlain(line, max, firstPrefix, restPrefix));
  return out;
}
const BULLETS = ['•', '◦', '▪'];
function mdPlain(line, max, firstPrefix, restPrefix, base) {
  if (!line.trim()) return [''];
  if (/^\s*([-*_])\s*\1\s*\1[\s\-*_]*$/.test(line)) return [firstPrefix + C.faint('─'.repeat(Math.max(4, Math.min(40, max - width(firstPrefix)))))];
  const h = /^\s{0,3}(#{1,6})\s+(.*?)(\s+#+)?\s*$/.exec(line);
  if (h) return wrapSegs(inlineSegs(h[2], compose(base, h[1].length === 1 ? (s) => C.bold(C.underline(s)) : C.bold)), max, firstPrefix, restPrefix);
  const q = /^\s*((?:>\s?)+)(.*)$/.exec(line);
  if (q) {
    const bar = C.faint('▎ '.repeat((q[1].match(/>/g) || []).length));
    return mdPlain(q[2], max, firstPrefix + bar, restPrefix + bar, C.dim).map((l) => (l === '' ? firstPrefix + bar : l));
  }
  const li = /^(\s*)([-*+]|\d+[.)])\s+(.*)$/.exec(line);
  if (li) {
    const indent = li[1].replace(/\t/g, '    ');
    const depth = Math.min(Math.floor(indent.length / 2), 6);
    let text = li[3], mark;
    const task = /^\[([ xX])\]\s+(.*)$/.exec(text);
    if (task) { mark = task[1] === ' ' ? C.dim('○ ') : C.green('✓ '); text = task[2]; }
    const bullet = /\d/.test(li[2]) ? li[2] + ' ' : BULLETS[depth % BULLETS.length] + ' ';
    const lead = ' '.repeat(Math.min(indent.length, 12));
    const segs = inlineSegs(text, task && task[1] !== ' ' ? C.dim : base);
    return wrapSegs(segs, max, firstPrefix + lead + (mark || bullet), restPrefix + lead + ' '.repeat(width(mark ? '○ ' : bullet)));
  }
  return wrapSegs(inlineSegs(line.replace(/<br\s*\/?>/gi, ' '), base), max, firstPrefix, restPrefix);
}
/** 一段文字结束：攒着的表格排出来，没关的代码块补上底边 */
function mdEnd(st, max, prefix = '') {
  const out = flushTable(st, max);
  if (st.code) { st.code = null; out.push(prefix + C.faint('└─')); }
  return out;
}
/** 流式预览：不改 st，把攒着的表格和正在打的半行一起排出来 */
function mdPreview(partial, st, max, firstPrefix, restPrefix) {
  const s = { ...st, code: st.code && { ...st.code }, table: st.table && { ...st.table, rows: st.table.rows.slice() } };
  let ln = partial || '';
  if (ln && !s.code && /^\s*\|/.test(ln) && !/^\s*\|.*\|\s*$/.test(ln)) ln += '|';
  const out = ln ? mdLine(ln, s, max, firstPrefix, restPrefix) : [];
  return out.concat(flushTable(s, max));
}

/** 按显示宽度截断带颜色的行（不加省略号，保留转义序列） */
function clip(s, max) {
  if (width(s) <= max) return s;
  let w = 0, out = '', styled = false;
  for (const part of String(s).split(/(\x1b\[[0-9;?]*[A-Za-z])/)) {
    if (part.startsWith('\x1b[')) { out += part; styled = part !== '\x1b[0m'; continue; }
    for (const ch of part) {
      const cw = charWidth(ch.codePointAt(0));
      if (w + cw > max) return styled ? out + '\x1b[0m' : out;
      out += ch; w += cw;
    }
  }
  return styled ? out + '\x1b[0m' : out;
}

// ---- 屏幕 ----
// 默认「固定布局」：进备用屏，上面是自己管理的对话视口（可滚轮/PageUp 翻），底部实时区（输入框、状态行等）钉在终端最下面，
// 不跟着滚动走。letoy 默认内联模式（手机 AnsiTerm 不做备用屏，对话进终端自己的滚动区
// 可以直接触摸滚）；LETOY_TUI_FIXED=1 开固定布局（ssh 到 PC 终端时更好看）。
const MAX_HIST = 20000;
class Screen {
  constructor(out = process.stdout) {
    this.out = out;
    this.fixed = process.env.LETOY_TUI_FIXED === '1';
    // 滚轮模式（默认）：开鼠标上报，滚轮/滑动一定归程序，输入区稳稳钉住，但终端原生的拖选被程序截走。
    // 选择模式（Ctrl+T 切换）：关掉上报，鼠标直接拖选复制；滚轮靠 ?1007（备用屏里变 ↑↓，看终端支不支持）。
    this.mouse = this.fixed && process.env.LETOY_TUI_MOUSE !== '0';
    this.caretRow = 0;     // 内联模式：光标在实时区的第几行（从实时区顶部数）
    this.pending = [];     // 内联模式：待提交到滚动区的行
    this.hist = [];        // 固定模式：对话行
    this.off = 0;          // 固定模式：从底部往上翻了几行
    this.prev = null;      // 固定模式：上一帧每个屏幕行的内容（只重画变了的）
    this.alt = false;
    this.build = () => ({ lines: [], caret: null });
    this.timer = null;
    this.paused = false;
  }
  get cols() { return Math.max(24, (this.out.columns || 80) - 1); }
  get rows() { return Math.max(8, this.out.rows || 24); }
  commit(lines) {
    if (!Array.isArray(lines)) lines = [lines];
    if (this.fixed) {
      const add = [];
      for (const l of lines) add.push(...String(l).split('\n'));
      this.hist.push(...add);
      if (this.off > 0) this.off += add.length; // 翻着看旧内容时，新内容不把视口顶走
      if (this.hist.length > MAX_HIST) { const d = this.hist.length - MAX_HIST; this.hist.splice(0, d); this.off = Math.max(0, this.off - d); }
    } else this.pending.push(...lines);
    this.schedule();
  }
  setLive(build) { this.build = build; this.schedule(); }
  schedule() {
    if (this.timer || this.paused) return;
    this.timer = setImmediate(() => { this.timer = null; this.flush(); });
  }
  /** 对话视口往上（lines>0）/往下（lines<0）翻 */
  scroll(lines) {
    if (!this.fixed) return;
    const o = Math.max(0, this.off + lines);
    if (o === this.off) return;
    this.off = o;
    this.schedule();
  }
  scrollPage(dir) { this.scroll(dir * Math.max(1, this.rows - 6)); }
  toBottom() { if (this.off) { this.off = 0; this.schedule(); } }

  flush() {
    if (this.paused) return;
    if (this.fixed) return this.flushFixed();
    const { lines: raw, caret } = this.build();
    // 实时区不能比屏幕高，否则上移光标回不到顶部
    const maxH = this.rows - 1;
    const W = this.cols;
    let lines = raw.map((line) => clip(String(line).replace(/\r?\n/g, ' '), W));
    let cut = 0;
    if (lines.length > maxH) { cut = lines.length - maxH; lines = lines.slice(cut); }
    let s = '\r' + (this.caretRow > 0 ? `\x1b[${this.caretRow}A` : '') + '\x1b[J';
    if (this.pending.length) { s += this.pending.map((line) => clip(line, W)).join('\r\n') + '\r\n'; this.pending = []; }
    s += lines.join('\r\n');
    const last = Math.max(0, lines.length - 1);
    if (caret && caret.row - cut >= 0) {
      const row = caret.row - cut;
      if (last - row > 0) s += `\x1b[${last - row}A`;
      s += '\r' + (caret.col > 0 ? `\x1b[${caret.col}C` : '') + '\x1b[?25h';
      this.caretRow = row;
    } else {
      s += '\x1b[?25l';
      this.caretRow = last;
    }
    this.out.write(s);
  }
  flushFixed() {
    this.enter();
    const R = this.rows, W = this.cols;
    const { lines: raw, caret } = this.build();
    // 实时区最多占 R-1 行，超出的从最上面裁（保证输入框和状态行永远在屏幕最底）
    let live = raw, cut = 0;
    if (live.length > R - 1) { cut = live.length - (R - 1); live = live.slice(cut); }
    const V = R - live.length;                         // 对话视口高度
    const maxOff = Math.max(0, this.hist.length - V);
    if (this.off > maxOff) this.off = maxOff;
    const end = this.hist.length - this.off, start = Math.max(0, end - V);
    const rows = [];
    for (let i = start; i < end; i++) rows.push(this.hist[i]);
    while (rows.length < V) rows.push('');
    if (!this.mouse && V > 0) rows[V - 1] = C.yellow('✂ 选择模式：鼠标可直接拖选复制 · Ctrl+T 切回滚轮模式');
    else if (this.off > 0 && V > 0) rows[V - 1] = C.dim(`↓ 上翻了 ${this.off} 行 · 滚轮下滑 / PageDown / 输入回到底部`);
    rows.push(...live);
    const resized = !this.prev || this.prevRC !== R + 'x' + W;
    let s = '\x1b[?2026h\x1b[?25l';
    if (resized) s += '\x1b[2J';
    for (let r = 0; r < R; r++) {
      const line = clip(String(rows[r]).replace(/\r?\n/g, ' '), W) + '\x1b[0m'; // 一行里混进换行会撕裂整屏
      if (!resized && this.prev[r] === line) continue;
      s += `\x1b[${r + 1};1H${line}\x1b[K`;
    }
    this.prev = rows.map((l) => clip(String(l).replace(/\r?\n/g, ' '), W) + '\x1b[0m');
    this.prevRC = R + 'x' + W;
    if (caret && caret.row - cut >= 0) s += `\x1b[${V + caret.row - cut + 1};${caret.col + 1}H\x1b[?25h`;
    s += '\x1b[?2026l';
    this.out.write(s);
  }
  enter() {
    if (!this.fixed || this.alt) return;
    this.alt = true;
    this.prev = null;
    this.out.write('\x1b[?1049h\x1b[2J\x1b[H' + this.mouseSeq());
  }
  mouseSeq() { return this.mouse ? '\x1b[?1007l\x1b[?1000h\x1b[?1006h' : '\x1b[?1006l\x1b[?1000l\x1b[?1007h'; }
  /** 滚轮模式 ⇄ 选择模式 */
  toggleMouse() {
    this.mouse = !this.mouse;
    if (this.alt) this.out.write(this.mouseSeq());
    this.prev = null;
    this.schedule();
  }
  leave() {
    if (!this.alt) return;
    this.alt = false;
    this.out.write('\x1b[?1006l\x1b[?1000l\x1b[?1007l\x1b[?1049l\x1b[?25h');
  }
  /** 清掉实时区、交出终端（进原生模式前 / 退出前） */
  release() {
    if (this.fixed) { this.leave(); this.paused = true; return; }
    this.flushPending();
    this.out.write('\r' + (this.caretRow > 0 ? `\x1b[${this.caretRow}A` : '') + '\x1b[J\x1b[?25h');
    this.caretRow = 0;
    this.paused = true;
  }
  flushPending() {
    if (!this.pending.length) return;
    const b = this.build; this.build = () => ({ lines: [], caret: null }); this.flush(); this.build = b;
  }
  resume() { this.paused = false; this.caretRow = 0; this.prev = null; this.schedule(); }
  clear() {
    this.pending = [];
    this.hist = [];
    this.off = 0;
    this.prev = null;
    if (!this.fixed) this.out.write('\x1b[2J\x1b[3J\x1b[H');
    this.caretRow = 0;
    this.schedule();
  }
}

module.exports = { C, strip, clip, width, trunc, pad, wrap, wrapSegs, inlineSegs, mdLine, mdEnd, mdPreview, Screen, charWidth };
