'use strict';
// workerd 的 UDS HTTP 客户端：App 和 TUI 走同一套
// 接口、同一个 workerd，写会话的只有 workerd 一个，所以两边实时一致。
// /chat、/events 是 ndjson 流——workerd 侧关 chunked 走 EOF 定界（手写客户端
// 和 node http 都读得到 end）。
const http = require('node:http');

class Api {
  constructor(sock) { this.sock = sock; }

  _open(method, p, body, timeoutMs) {
    const data = body === undefined ? null : Buffer.from(JSON.stringify(body));
    const headers = {};
    if (data) { headers['Content-Type'] = 'application/json'; headers['Content-Length'] = data.length; }
    const req = http.request({ socketPath: this.sock, method, path: p, headers });
    if (timeoutMs) req.setTimeout(timeoutMs, () => req.destroy(new Error('超时')));
    req.end(data);
    return req;
  }

  /** 普通请求 → { status, data }；连不上抛异常 */
  request(method, p, body, timeoutMs = 15000) {
    return new Promise((resolve, reject) => {
      const req = this._open(method, p, body, timeoutMs);
      req.on('error', reject);
      req.on('response', (res) => {
        let s = '';
        res.setEncoding('utf8');
        res.on('data', (d) => { s += d; });
        res.on('end', () => {
          let data = s;
          try { data = JSON.parse(s); } catch {}
          resolve({ status: res.statusCode, data });
        });
        res.on('error', reject);
      });
    });
  }
  get(p, timeoutMs) { return this.request('GET', p, undefined, timeoutMs); }
  post(p, body, timeoutMs) { return this.request('POST', p, body || {}, timeoutMs); }
  async json(p) {
    const r = await this.get(p).catch((e) => { throw new Error(connText(e)); });
    if (r.status !== 200) { const e = new Error(errText(r)); e.status = r.status; throw e; }
    return r.data;
  }

  /**
   * NDJSON 流：onObj 每行一个对象；结束 onEnd({ status, data, error })。
   * 非 200 时 data 为响应体（JSON）。返回 { abort }。
   */
  stream(method, p, body, onObj, onEnd) {
    let done = false;
    const end = (x) => { if (!done) { done = true; onEnd(x); } };
    const req = this._open(method, p, body, 0);
    req.on('error', (e) => end({ status: 0, error: e }));
    req.on('response', (res) => {
      res.setEncoding('utf8');
      let buf = '';
      if (res.statusCode !== 200) {
        res.on('data', (d) => { buf += d; });
        res.on('end', () => { let data = buf; try { data = JSON.parse(buf); } catch {} end({ status: res.statusCode, data }); });
        res.on('error', (e) => end({ status: res.statusCode, error: e }));
        res.on('close', () => { let data = buf; try { data = JSON.parse(buf); } catch {} end({ status: res.statusCode, data }); });
        return;
      }
      res.on('data', (d) => {
        buf += d;
        let i;
        while ((i = buf.indexOf('\n')) >= 0) {
          const line = buf.slice(0, i).trim();
          buf = buf.slice(i + 1);
          if (!line) continue;
          let o; try { o = JSON.parse(line); } catch { continue; }
          try { onObj(o); } catch (e) { process.stderr.write(String(e.stack || e) + '\n'); }
        }
      });
      res.on('end', () => end({ status: 200 }));
      res.on('error', (e) => end({ status: 200, error: e }));
      res.on('close', () => end({ status: 200 }));
    });
    return { abort: () => { done = true; req.destroy(); } };
  }

  health() { return this.get('/health', 2500).then((r) => r.status === 200, () => false); }
}

// workerd 错误码 → 人话。原来 CLI/TUI 直接把 `HTTP 409: {"error":"session_busy"}`、
// `发送失败：unknown_session` 这类原文甩给用户，看不出该怎么办。
const ERRORS = {
  session_busy: '这个会话另一边正在回复，等它说完再发',
  unknown_session: '会话不存在（可能已在另一边删除）',
  not_found: '找不到（可能已在另一边删除）',
  worker_mismatch: '会话不属于这个 Worker',
  bad_worker: '未知 Worker',
  bad_effort: '这个 Worker 不支持该思考强度',
  bad_model: '模型名不合法',
  no_msg: '消息是空的',
  bad_image_path: '图片只能放在 /media、/tmp、/root 下（文件名不含子目录）',
  image_not_found: 'workerd 读不到这张图',
  msg_too_large: '消息太大',
  bad_json: '请求格式错误',
  no_such_dir: '工作目录不存在或不是绝对目录',
  bad_title: '会话标题不能为空',
  api_key_required: '请填写 API Key；无密钥端点需指定 noKey:true',
};
/** 失败结果（Api 的 {status,data,error} 或 Error）→ 一句中文 */
function errText(x) {
  if (!x) return '未知错误';
  if (x instanceof Error) return connText(x);
  if (x.error) return connText(x.error);
  if (x.data && typeof x.data.message === 'string' && x.data.message.trim()) return x.data.message;
  const code = x.data && typeof x.data === 'object' ? x.data.error : null;
  if (code) return ERRORS[code] || code;
  return 'HTTP ' + x.status;
}
/** 连不上 UDS 的系统错误（ENOENT/ECONNREFUSED）翻成「workerd 没在跑」 */
function connText(e) {
  if (e && (e.code === 'ENOENT' || e.code === 'ECONNREFUSED')) return '连不上 workerd：App 没在运行或 workerd 还没起来';
  return String((e && e.message) || e);
}

module.exports = { Api, ERRORS, errText, connText };
