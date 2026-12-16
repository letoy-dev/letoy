'use strict';
// Worker 原始事件归一化为步骤快照；正文仍按文本分段规则累积。
const os = require('node:os');
const tilde = (p) => typeof p === 'string' && (p === os.homedir() || p.startsWith(os.homedir() + '/')) ? '~' + p.slice(os.homedir().length) : p;
const first = (s) => String(s || '').split(/\r?\n/)[0];
const clip = (s, n) => Array.from(String(s || '')).slice(0, n).join('');
const contentText = (c) => typeof c === 'string' ? c : Array.isArray(c)
  ? c.filter((b) => b && b.type === 'text').map((b) => b.text).join('\n') : '';
const stringify = (v) => typeof v === 'string' ? v : JSON.stringify(v == null ? {} : v);
function toolArg(name, input) {
  if (!input || typeof input !== 'object') return '';
  let arg;
  switch (name) {
    case 'Bash': arg = first(input.command); break;
    case 'Read': case 'Write': case 'Edit': case 'MultiEdit': case 'NotebookEdit': case 'Delete': case 'ViewImage':
      arg = tilde(input.file_path || input.notebook_path || ''); break;
    case 'Grep': arg = (input.pattern || '') + (input.path ? ` · ${tilde(input.path)}` : ''); break;
    case 'Glob': arg = input.pattern; break;
    case 'WebFetch': arg = input.url; break;
    case 'WebSearch': arg = input.query; break;
    case 'Task': case 'Agent': arg = input.description; break;
    case 'TodoWrite': arg = Array.isArray(input.todos) ? `${input.todos.length} 项` : ''; break;
    case 'Skill': arg = input.skill; break;
    default: arg = Object.values(input).find((v) => typeof v === 'string' && v.trim());
  }
  return clip(first(arg), 200);
}
function toolTitle(name, arg = '') {
  const verbs = { Bash: '运行', Read: '读取', Write: '新建', Edit: '编辑', MultiEdit: '编辑', NotebookEdit: '编辑',
    Delete: '删除', Grep: '搜索', Glob: '查找文件', WebFetch: '打开网页', WebSearch: '联网搜索', Task: '子任务', Agent: '子任务', TodoWrite: '更新待办' };
  const m = /^mcp__(.+?)__(.+)$/.exec(name || '');
  return clip(`${m ? `${m[1]} · ${m[2]}` : verbs[name] || name || 'Tool'}${arg ? ' ' + arg : ''}`, 80);
}
function claudeSteps(e) {
  const ops = [];
  const message = e.message || {};
  const blocks = Array.isArray(message.content) ? message.content : [];
  blocks.forEach((b, i) => {
    if (!b) return;
    if (e.type === 'assistant') {
      if (b.type === 'text' && b.text) ops.push({ op: 'text', id: message.id, text: b.text, append: true });
      else if (b.type === 'thinking' || b.type === 'redacted_thinking') ops.push({ op: 'upsert', step: {
        id: `${message.id || 'message'}#t${i}`, kind: 'thinking', name: '', arg: '', status: 'ok',
        title: b.type === 'redacted_thinking' ? '思考（已加密）' : '思考：' + clip(first(b.thinking), 60),
        ...(b.type === 'thinking' ? { detail: { output: b.thinking || '' } } : {}),
      } });
      else if (b.type === 'tool_use') ops.push({ op: 'upsert', step: {
        id: b.id, kind: 'tool', name: b.name, arg: toolArg(b.name, b.input),
        title: toolTitle(b.name, toolArg(b.name, b.input)), status: 'running', detail: { input: stringify(b.input) },
      } });
    } else if (e.type === 'user' && b.type === 'tool_result') ops.push({ op: 'result', id: b.tool_use_id,
      status: b.is_error ? 'error' : 'ok', detail: { output: contentText(b.content) } });
  });
  if (e.type === 'result' && Array.isArray(e.permission_denials)) {
    e.permission_denials.forEach((d, i) => ops.push({ op: 'result', id: d.tool_use_id, denialId: d.tool_use_id || `denial#${i}`, denied: true, status: 'error' }));
  }
  return ops;
}
function codexSteps(e) {
  if (!['item.started', 'item.updated', 'item.completed'].includes(e.type) || !e.item) return [];
  const it = e.item, type = it.type;
  if (type === 'agent_message') return it.text ? [{ op: 'text', id: it.id || 'message', text: it.text }] : [];
  const done = e.type === 'item.completed' || it.status === 'completed';
  const failed = it.status === 'failed' || !!it.error || (it.exit_code != null && it.exit_code !== 0);
  const step = { id: it.id, kind: 'tool', name: '', arg: '', title: '', status: failed ? 'error' : done ? 'ok' : 'running' };
  switch (type) {
    case 'command_execution':
      step.name = 'Bash'; step.arg = first(it.command);
      step.detail = { input: it.command || '', output: it.aggregated_output || '', ...(it.exit_code != null ? { exit: it.exit_code } : {}) };
      if (it.exit_code === 0 && !failed) step.status = 'ok';
      break;
    case 'file_change': {
      const files = (it.changes || []).map((f) => ({ path: f.path, kind: f.kind }));
      step.name = files.length === 1 ? ({ add: 'Write', update: 'Edit', delete: 'Delete' }[files[0].kind] || 'Edit') : 'Edit';
      step.arg = files.length ? tilde(files[0].path) + (files.length > 1 ? ` 等 ${files.length} 个文件` : '') : '';
      step.detail = { files }; break;
    }
    case 'mcp_tool_call': {
      step.name = `mcp__${it.server}__${it.tool}`;
      let args = it.arguments;
      if (typeof args === 'string') { try { args = JSON.parse(args); } catch { args = { input: args }; } }
      step.arg = toolArg(step.name, args);
      step.detail = { input: stringify(it.arguments), output: it.error ? it.error.message || stringify(it.error)
        : contentText(it.result && it.result.content) || contentText(it.result) || (it.result && it.result.text) || '' };
      break;
    }
    case 'web_search': step.name = 'WebSearch'; step.arg = it.query || ''; break;
    case 'todo_list': {
      const items = it.items || [], completed = items.filter((x) => x.completed).length;
      step.name = 'TodoWrite'; step.arg = `${items.length} 项（已完成 ${completed}）`;
      step.detail = { output: items.map((x) => `[${x.completed ? 'x' : ' '}] ${x.text}`).join('\n') }; break;
    }
    case 'reasoning': case 'agent_reasoning':
      step.kind = 'thinking'; step.title = '思考：' + clip(first(it.text), 60); step.detail = { output: it.text || '' }; break;
    default: return [];
  }
  if (step.kind === 'tool') step.title = toolTitle(step.name, clip(step.arg, 200));
  return [{ op: 'upsert', step, throttle: e.type === 'item.updated' }];
}
// dsh（DeepSeek Harness headless --json）：工具名小写下划线，映射到 letoy 统一的
// 工具名以复用 toolArg/toolTitle；未知工具原名透传（mcp__ 前缀同样适用）。
const DSH_TOOLS = { bash: 'Bash', read: 'Read', write: 'Write', edit: 'Edit', read_image: 'ViewImage',
  glob: 'Glob', grep: 'Grep', web_fetch: 'WebFetch', web_search: 'WebSearch', todo_write: 'TodoWrite',
  subagent: 'Task', subagent_fork: 'Task', skill: 'Skill' };
function dshSteps(e) {
  const stepKey = `dsh#${e.letoyStep == null ? 0 : e.letoyStep}`;
  switch (e.type) {
    case 'text': return e.text ? [{ op: 'text', id: stepKey, text: e.text, append: true }] : [];
    case 'thinking': return e.text ? [{ op: 'upsert', step: { id: `${stepKey}#t`, kind: 'thinking', name: '', arg: '',
      status: 'ok', title: '思考：' + clip(first(e.text), 60), detail: { output: e.text } } }] : [];
    case 'tool_call': {
      if (!e.callId) return [];
      const name = DSH_TOOLS[e.tool] || e.tool || 'Tool';
      let input = e.input;
      if (e.tool === 'web_search' && input && Array.isArray(input.queries)) input = { ...input, query: input.queries.join(' · ') };
      const arg = toolArg(name, input);
      return [{ op: 'upsert', step: { id: e.callId, kind: 'tool', name, arg, title: toolTitle(name, arg),
        status: 'running', detail: { input: stringify(e.input) } } }];
    }
    case 'tool_result': return e.callId ? [{ op: 'result', id: e.callId, status: e.status === 'error' ? 'error' : 'ok',
      detail: { output: typeof e.result === 'string' ? e.result : stringify(e.result) } }] : [];
    default: return [];
  }
}
// agy（Google Antigravity CLI --output-format stream-json）：
// step_update 里的 tool_name 映射到 letoy 统一工具名以复用 toolArg/toolTitle。
const AGY_TOOLS = {
  run_command: 'Bash',
  view_file: 'Read', read_file: 'Read',
  write_to_file: 'Write', write_file: 'Write',
  replace_file_content: 'Edit', multi_replace_file_content: 'Edit', edit_file: 'Edit', sed_file: 'Edit',
  notebook_edit: 'NotebookEdit',
  grep_search: 'Grep',
  find_by_name: 'Glob', list_dir: 'Glob',
  search_web: 'WebSearch',
  read_url_content: 'WebFetch', open_browser_url: 'WebFetch',
  invoke_subagent: 'Task', browser_subagent: 'Task',
};
function agyToolInput(toolName, params) {
  if (!params || typeof params !== 'object') return {};
  const out = { ...params };
  if (params.CommandLine && !out.command) out.command = params.CommandLine;
  if ((params.Path || params.AbsolutePath || params.TargetFile) && !out.file_path) {
    out.file_path = params.Path || params.AbsolutePath || params.TargetFile;
  }
  if (params.Query && !out.pattern && !out.query) {
    if (toolName === 'grep_search') out.pattern = params.Query;
    else out.query = params.Query;
  }
  if (params.SearchPath && !out.path) out.path = params.SearchPath;
  if (params.Pattern && !out.pattern) out.pattern = params.Pattern;
  if (params.SearchDirectory && !out.pattern) out.pattern = params.SearchDirectory;
  if (params.DirectoryPath && !out.pattern) out.pattern = params.DirectoryPath;
  if (params.Url && !out.url) out.url = params.Url;
  if ((params.Role || params.TaskName || params.Prompt) && !out.description) {
    out.description = params.Role || params.TaskName || params.Prompt;
  }
  return out;
}
function agySteps(e) {
  if (!e || e.event !== 'step_update' || !e.step_update) return [];
  const su = e.step_update;
  const idx = su.step_index != null ? su.step_index : 0;
  const stepKey = `agy#${idx}`;
  if (su.step_type === 'agent_response') {
    const ops = [];
    const delta = su.thinking_delta || '';
    const fullThought = su.thought || '';
    if (delta) {
      const done = String(su.state || '').toUpperCase() === 'DONE';
      ops.push({ op: 'upsert', appendOutput: true, throttle: true, step: {
        id: `${stepKey}#t`, kind: 'thinking', name: '', arg: '', status: done ? 'ok' : 'running',
        title: '思考：' + clip(first(delta), 60), detail: { output: delta },
      } });
    } else if (fullThought) {
      ops.push({ op: 'upsert', step: {
        id: `${stepKey}#t`, kind: 'thinking', name: '', arg: '', status: 'ok',
        title: '思考：' + clip(first(fullThought), 60), detail: { output: fullThought },
      } });
    }
    if (su.text_delta) ops.push({ op: 'text', id: stepKey, text: su.text_delta, append: true });
    return ops;
  }
  if (su.step_type === 'tool') {
    const info = su.tool_info || {};
    const rawName = su.tool_name || info.name || 'Tool';
    const params = info.parameters || {};
    const name = rawName === 'call_mcp_tool' && params.ServerName && params.ToolName
      ? `mcp__${params.ServerName}__${params.ToolName}`
      : (AGY_TOOLS[rawName] || rawName);
    const arg = toolArg(name, agyToolInput(rawName, params));
    const state = String(su.state || '').toUpperCase();
    const failed = state === 'ERROR' || state === 'FAILED' || state === 'CANCELLED' || !!info.error;
    const status = failed ? 'error' : state === 'DONE' ? 'ok' : 'running';
    const detail = { input: stringify(params) };
    if (info.output != null) detail.output = typeof info.output === 'string' ? info.output : stringify(info.output);
    else if (info.error) detail.output = typeof info.error === 'string' ? info.error : stringify(info.error);
    return [{ op: 'upsert', step: { id: `${stepKey}#tool`, kind: 'tool', name, arg, title: toolTitle(name, arg), status, detail } }];
  }
  return [];
}
function byteClip(s, n) {
  let out = '', size = 0;
  for (const c of String(s || '')) { size += Buffer.byteLength(c); if (size > n) break; out += c; }
  return out;
}
function tailByteClip(s, n) {
  const str = String(s || '');
  if (Buffer.byteLength(str) <= n) return str;
  // 从末尾向前扫描最多 n 字节，O(n) 不对整串 Array.from/reverse（防数 MB 工具输出卡死事件循环）
  let size = 0, i = str.length;
  while (i > 0) {
    let start = i - 1;
    const c = str.charCodeAt(start);
    if (c >= 0xDC00 && c <= 0xDFFF && start > 0 && str.charCodeAt(start - 1) >= 0xD800 && str.charCodeAt(start - 1) <= 0xDBFF) {
      start--;
    }
    const bytes = Buffer.byteLength(str.slice(start, i));
    if (size + bytes > n) break;
    size += bytes;
    i = start;
  }
  return str.slice(i);
}
function bounded(step) {
  const s = { ...step, arg: clip(first(step.arg), 200), title: clip(first(step.title), 80) };
  if (s.detail) {
    s.detail = { ...s.detail };
    if (s.detail.input != null) {
      const t = String(s.detail.input); s.detail.input = byteClip(t, 1024);
      if (s.detail.input !== t) s.detail.truncated = true;
    }
    if (s.detail.output != null) {
      // 思考过程是给人读的全文（App 0.38 单独成块展示），上限放宽到 32KB；
      // 工具输出仍 2KB（头 1450 + 尾 450，中间省略）
      const t = String(s.detail.output), think = s.kind === 'thinking';
      const cap = think ? 32768 : 2048, headN = think ? 30000 : 1450, tailN = think ? 2000 : 450;
      if (Buffer.byteLength(t) > cap) {
        const head = byteClip(t, headN), tail = tailByteClip(t, tailN);
        const omitted = Math.max(0, t.length - head.length - tail.length);
        s.detail.output = `${head}…省略 ${omitted} 字…${tail}`;
        s.detail.truncated = true;
      }
    }
    if (s.detail.files) {
      const files = s.detail.files;
      s.detail.files = files.slice(0, 300).map((f) => ({ path: clip(f.path, 200), kind: f.kind }));
      if (files.length > 300 || files.some((f) => Array.from(String(f.path || '')).length > 200)) s.detail.truncated = true;
    }
  }
  return s;
}
function createTurn({ worker, strip = (s) => String(s || ''), now = Date.now } = {}) {
  const steps = new Map(), segments = new Map(), markers = new Map(), sent = new Map(), denied = new Set();
  const rawOutputs = new Map(), dirty = new Set();
  let partial = '', seq = 0, anonymous = 0;
  const appendRawOutput = (id, kind, chunk) => {
    const cap = kind === 'thinking' ? 32768 : 2048;
    const headN = kind === 'thinking' ? 30000 : 1450;
    const tailN = kind === 'thinking' ? 2000 : 450;
    let st = rawOutputs.get(id);
    if (!st) {
      const prior = steps.get(id);
      const init = prior && prior.detail && prior.detail.output ? String(prior.detail.output) : '';
      st = { text: init, head: null, tail: '', omitted: 0, cap, headN, tailN };
      rawOutputs.set(id, st);
    }
    const add = String(chunk || '');
    if (st.head === null) {
      st.text += add;
      if (Buffer.byteLength(st.text) > st.cap) {
        st.head = byteClip(st.text, st.headN);
        st.tail = tailByteClip(st.text, st.tailN);
        st.omitted = Math.max(0, st.text.length - st.head.length - st.tail.length);
        st.text = null;
      }
    } else if (add) {
      const combined = st.tail + add;
      const nextTail = tailByteClip(combined, st.tailN);
      st.omitted += Math.max(0, combined.length - nextTail.length);
      st.tail = nextTail;
    }
    return st;
  };
  const renderRawOutput = (st) => (st.head === null
    ? { output: st.text, truncated: false }
    : { output: `${st.head}…省略 ${st.omitted} 字…${st.tail}`, truncated: true });
  const upsert = (s, clone = true) => {
    const prior = steps.get(s.id);
    const next = bounded({ ...s, seq: prior ? prior.seq : seq++ });
    steps.set(next.id, next);
    return clone ? JSON.parse(JSON.stringify(next)) : next;
  };
  const storeRaw = (s) => {
    const prior = steps.get(s.id);
    const next = { ...s, seq: prior ? prior.seq : seq++ };
    steps.set(next.id, next);
    return next;
  };
  const materialize = (s) => {
    const st = rawOutputs.get(s.id);
    if (!st) return bounded(s);
    const { output, truncated } = renderRawOutput(st);
    const base = { ...s, arg: clip(first(s.arg), 200), title: clip(first(s.title), 80),
      detail: { ...(s.detail || {}), output, ...(truncated ? { truncated: true } : {}) } };
    steps.set(base.id, base);
    return base;
  };
  return {
    apply(ops) {
      const out = [];
      for (const op of ops) {
        if (op.op === 'text') {
          const id = op.id || `text#${anonymous++}`;
          const t = strip(op.append ? (markers.get(id) || '') + op.text : op.text);
          markers.set(id, t);
          const thinkId = `${id}#t`;
          const thinkStep = steps.get(thinkId);
          if (thinkStep && thinkStep.kind === 'thinking' && thinkStep.status === 'running') {
            const done = materialize({ ...thinkStep, status: 'ok' });
            dirty.delete(thinkId);
            sent.set(thinkId, now());
            out.push(JSON.parse(JSON.stringify(done)));
          }
          if (t) out.push(upsert({ id, kind: 'text', name: '', arg: '', title: clip(first(t), 60), status: 'ok' }));
        } else if (op.op === 'result') {
          if (op.denied) denied.add(op.denialId || op.id);
          const prior = steps.get(op.id);
          if (!prior) continue;
          rawOutputs.delete(op.id);
          dirty.delete(op.id);
          out.push(upsert({ ...prior, ...(op.status ? { status: op.status } : {}),
            ...(op.denied ? { denied: true } : {}), ...(op.detail ? { detail: { ...prior.detail, ...op.detail } } : {}) }));
        } else if (op.op === 'upsert' && op.step && op.step.id) {
          let stepIn = op.step;
          const time = now();
          if (op.appendOutput) {
            const st = appendRawOutput(stepIn.id, stepIn.kind, stepIn.detail && stepIn.detail.output);
            const titleSrc = st.head === null ? st.text : st.head;
            const prior = steps.get(stepIn.id);
            stepIn = {
              ...stepIn,
              title: stepIn.kind === 'thinking' ? '思考：' + clip(first(titleSrc), 60) : stepIn.title,
              detail: { ...(prior && prior.detail), ...(stepIn.detail) },
            };
            const throttled = op.throttle && stepIn.status === 'running' && sent.has(stepIn.id) && time - sent.get(stepIn.id) < 250;
            if (throttled) {
              storeRaw(stepIn);
              dirty.add(stepIn.id);
              continue;
            }
            const next = materialize(storeRaw(stepIn));
            dirty.delete(stepIn.id);
            sent.set(stepIn.id, time);
            out.push(JSON.parse(JSON.stringify(next)));
            continue;
          }
          rawOutputs.delete(stepIn.id);
          const throttled = op.throttle && stepIn.status === 'running' && sent.has(stepIn.id) && time - sent.get(stepIn.id) < 250;
          if (throttled) {
            upsert(stepIn, false);
            dirty.add(stepIn.id);
            continue;
          }
          const s = upsert(stepIn);
          dirty.delete(stepIn.id);
          sent.set(s.id, time);
          out.push(s);
        }
      }
      return out;
    },
    reset() {
      steps.clear(); segments.clear(); markers.clear(); sent.clear(); denied.clear();
      rawOutputs.clear(); dirty.clear();
      partial = ''; seq = 0; anonymous = 0;
    },
    text(e, t) {
      if (!arguments.length) return partial;
      if (t == null || (worker === 'claude' && e.type === 'result' && (e.is_error || /^error/.test(e.subtype || '')))) return null;
      if (worker === 'claude' && e.type === 'assistant') {
        if (!t) return null;
        const id = e.message && e.message.id || Symbol();
        segments.set(id, (segments.get(id) || '') + t);
        partial = strip([...segments.values()].join('\n\n'));
      } else if (worker === 'codex') {
        if (!t) return null;
        segments.set(e.item.id || 'message', t);
        partial = strip([...segments.values()].join('\n\n'));
      } else if (worker === 'dsh') {
        // 每步一段（工具前的旁白、工具后的结论）；text 事件按 8KB 截断，final 是
        // 末步的无损全文——到 final 时用它替换末段（更长才换，防空 final 抹掉正文）
        if (!t) return null;
        if (e.type === 'final') {
          const keys = [...segments.keys()];
          const last = keys[keys.length - 1];
          if (last === undefined) segments.set('dsh#final', t);
          else if (t.length > segments.get(last).length) segments.set(last, t);
        } else {
          const id = `dsh#${e.letoyStep == null ? 0 : e.letoyStep}`;
          segments.set(id, (segments.get(id) || '') + t);
        }
        partial = strip([...segments.values()].join('\n\n'));
      } else if (worker === 'agy') {
        if (!t) return null;
        if (e.event === 'result') {
          const keys = [...segments.keys()];
          const last = keys[keys.length - 1];
          // agy ACP 多步工具调用时 text_delta 已按 step_index 分段，而 result.response 是整轮拼接全文：
          // 仅在尚未收到分段（headless/无 delta）或单段需要补齐时采用，绝不用整轮全文覆写多段的末段
          if (last === undefined) segments.set('agy#final', t);
          else if (segments.size === 1 && t.length > segments.get(last).length) segments.set(last, t);
        } else {
          const idx = e.step_update && e.step_update.step_index != null ? e.step_update.step_index : 0;
          const id = `agy#${idx}`;
          segments.set(id, (segments.get(id) || '') + t);
        }
        partial = strip([...segments.values()].join('\n\n'));
      } else this.fullerText(t);
      return partial;
    },
    fullerText(t) { const clean = strip(t); if (clean.length > partial.length) partial = clean; },
    finalize(outcome) {
      const out = [];
      for (const s of steps.values()) {
        if (s.kind === 'thinking' && s.status === 'running') {
          const done = materialize({ ...s, status: 'ok' });
          dirty.delete(s.id);
          out.push(JSON.parse(JSON.stringify(done)));
        } else if (s.status === 'running') {
          dirty.delete(s.id);
          rawOutputs.delete(s.id);
          out.push(upsert({ ...s, status: 'error',
            detail: { ...s.detail, output: outcome === 'stopped' ? '已中断' : '未完成' } }));
        } else if (dirty.has(s.id)) {
          const done = materialize(s);
          dirty.delete(s.id);
          out.push(JSON.parse(JSON.stringify(done)));
        }
      }
      return out;
    },
    denials() { return denied.size; },
    toJSON() {
      for (const s of steps.values()) {
        if (dirty.has(s.id) || rawOutputs.has(s.id)) materialize(s);
      }
      let all = JSON.parse(JSON.stringify([...steps.values()]));
      if (all.length > 300) all = [...all.slice(0, 50), { id: 'letoy:omitted', seq: all[50].seq, kind: 'text', name: '', arg: '', status: 'ok', title: `…省略 ${all.length - 299} 步…` }, ...all.slice(-249)];
      // 超 96KB 先删工具输出，思考全文（给人读的）排在最后才删
      const thinkLast = [...all.filter((x) => x.kind !== 'thinking'), ...all.filter((x) => x.kind === 'thinking')];
      for (const field of ['output', 'input', 'files']) {
        for (const s of field === 'output' ? thinkLast : all) {
          if (Buffer.byteLength(JSON.stringify(all)) <= 96 * 1024) return all;
          if (s.detail && s.detail[field] != null) { delete s.detail[field]; s.detail.truncated = true; }
        }
      }
      for (const s of all) {
        if (Buffer.byteLength(JSON.stringify(all)) <= 96 * 1024) return all;
        s.arg = byteClip(s.arg, 64); s.title = byteClip(s.title, 80);
        if (s.detail) { delete s.detail; }
      }
      return all;
    },
  };
}
module.exports = { toolArg, toolTitle, tilde, claudeSteps, codexSteps, dshSteps, agySteps, createTurn };
