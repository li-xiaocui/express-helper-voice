'use strict';

/**
 * 取件助手 · 在线反馈中转（腾讯云函数 SCF，Node.js 16 / 18 / 20，零第三方依赖）
 *
 * 作用：接收 App「问题反馈」页提交的 JSON，使用环境变量 GH_TOKEN 在 GitHub 开源仓库
 *       创建一条 Issue，并返回 Issue 链接。可写令牌只保存在函数环境变量里，不随 APK 分发。
 *
 * 环境变量（函数配置 → 环境变量）：
 *   GH_TOKEN  必填：GitHub 细粒度令牌，仅授权本仓库 Issues: Read and write + Metadata: Read
 *   GH_REPO   选填：默认 li-xiaocui/express-helper-voice
 *   APP_KEY   选填：与 App 端约定的简单校验串（不填则不校验）
 *
 * 入口：index.main_handler
 * 请求：POST  JSON：{ content, version, versionCode, device, android, sdk, logs? }
 * 响应：{ ok: true, url: "https://github.com/.../issues/123", number: 123 }
 *       { ok: false, error: "原因" }
 *
 * 兼容：API 网关触发器（集成响应开/关均可）、Web 函数、HTTP API；GET 返回服务说明。
 */

const https = require('https');

const REPO = (process.env.GH_REPO || 'li-xiaocui/express-helper-voice').trim();
const TOKEN = (process.env.GH_TOKEN || '').trim();
const APP_KEY = (process.env.APP_KEY || '').trim();

const MAX_CONTENT = 3000;   // 反馈文字上限（字符）
const MAX_LOGS = 40000;     // 日志上限（字符），超出保留最近部分
const MAX_BODY = 60000;     // Issue 正文上限（GitHub 限制 65536）

function respond(statusCode, obj) {
  return {
    statusCode: statusCode,
    isBase64Encoded: false,
    headers: { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' },
    body: JSON.stringify(obj)
  };
}

/** 兼容事件函数 + API 网关 / Web 函数 / HTTP API 的请求结构。 */
function readRequest(event) {
  if (typeof event === 'string') {
    try {
      const parsed = JSON.parse(event);
      if (parsed && typeof parsed === 'object') event = parsed;
      else return { method: 'POST', body: event, headers: {} };
    } catch (e) {
      return { method: 'POST', body: event, headers: {} };
    }
  }
  if (!event || typeof event !== 'object') return { method: 'POST', body: '', headers: {} };
  const method = String(
    event.httpMethod ||
    (event.requestContext && event.requestContext.http && event.requestContext.http.method) ||
    'POST'
  ).toUpperCase();
  let body = event.body;
  if (body === undefined || body === null) body = '';
  if (typeof body !== 'string') body = JSON.stringify(body);
  if (event.isBase64Encoded) {
    try { body = Buffer.from(body, 'base64').toString('utf8'); } catch (e) {}
  }
  const headers = {};
  const hs = event.headers || {};
  Object.keys(hs).forEach(function (k) { headers[String(k).toLowerCase()] = hs[k]; });
  return { method: method, body: body, headers: headers };
}

function github(method, path, body) {
  return new Promise(function (resolve, reject) {
    const payload = body ? Buffer.from(JSON.stringify(body), 'utf8') : null;
    const headers = {
      'User-Agent': 'express-helper-feedback',
      'Accept': 'application/vnd.github+json',
      'Authorization': 'Bearer ' + TOKEN,
      'X-GitHub-Api-Version': '2022-11-28'
    };
    if (payload) {
      headers['Content-Type'] = 'application/json; charset=utf-8';
      headers['Content-Length'] = payload.length;
    }
    const req = https.request({
      hostname: 'api.github.com', port: 443, path: path, method: method, headers: headers, timeout: 15000
    }, function (r) {
      const chunks = [];
      r.on('data', function (c) { chunks.push(c); });
      r.on('end', function () {
        const text = Buffer.concat(chunks).toString('utf8');
        let json = null;
        try { json = JSON.parse(text); } catch (e) {}
        resolve({ status: r.statusCode, json: json, text: text });
      });
    });
    req.on('timeout', function () { req.destroy(new Error('github timeout')); });
    req.on('error', reject);
    if (payload) req.write(payload);
    req.end();
  });
}

function fmtTime() {
  const d = new Date(Date.now() + 8 * 3600 * 1000);
  return d.toISOString().replace('T', ' ').slice(0, 19) + '（北京时间）';
}

function buildIssue(content, data, logs) {
  const lines = content.split(/\r?\n/).map(function (s) { return s.trim(); }).filter(Boolean);
  const firstLine = lines[0] || '用户反馈';
  const shortTitle = firstLine.length > 28 ? firstLine.slice(0, 28) + '…' : firstLine;

  const version = String(data.version || '').trim();
  const versionCode = data.versionCode ? String(data.versionCode) : '';
  const device = String(data.device || '').trim() || '未知';
  const android = String(data.android || '').trim();
  const sdk = data.sdk ? String(data.sdk) : '';

  const title = ('[用户反馈] ' + shortTitle + (version ? ' · v' + version : '')).slice(0, 100);

  let body = '### 用户反馈\n\n' + content + '\n\n---\n\n**运行环境**\n\n'
    + '- App 版本：' + (version ? 'v' + version + (versionCode ? '（versionCode ' + versionCode + '）' : '') : '未知') + '\n'
    + '- 设备：' + device + '\n'
    + '- 系统：' + (android ? 'Android ' + android : '未知') + (sdk ? '（API ' + sdk + '）' : '') + '\n'
    + '- 提交时间：' + fmtTime() + '\n';

  if (logs && logs.trim()) {
    let lg = logs;
    if (lg.length > MAX_LOGS) lg = '（日志较长，仅保留最近部分）\n' + lg.slice(lg.length - MAX_LOGS);
    lg = lg.replace(/```/g, "'''");
    body += '\n<details>\n<summary>调试日志（最近 5 天，点击展开）</summary>\n\n```text\n' + lg + '\n```\n\n</details>\n';
  } else {
    body += '\n（未附带调试日志）\n';
  }
  if (body.length > MAX_BODY) body = body.slice(0, MAX_BODY) + '\n\n…（内容过长已截断）';
  return { title: title, body: body };
}

exports.main_handler = async function (event) {
  try {
    const req = readRequest(event);
    if (req.method === 'GET') {
      return respond(200, { ok: true, service: 'express-helper-feedback', hint: '请用 POST 提交 JSON：{content, version, device, ...}' });
    }
    if (req.method !== 'POST') return respond(405, { ok: false, error: '仅支持 POST' });
    if (APP_KEY && req.headers['x-app-key'] !== APP_KEY) return respond(403, { ok: false, error: '应用校验失败' });
    if (!TOKEN) return respond(500, { ok: false, error: '服务端未配置 GH_TOKEN' });

    let data;
    try { data = JSON.parse(req.body || '{}'); } catch (e) { return respond(400, { ok: false, error: '请求格式错误' }); }
    if (!data || typeof data !== 'object') return respond(400, { ok: false, error: '请求格式错误' });

    const content = String(data.content || '').trim();
    if (content.length < 2) return respond(400, { ok: false, error: '请填写反馈内容' });
    if (content.length > MAX_CONTENT * 2) return respond(413, { ok: false, error: '反馈内容过长' });
    const logs = typeof data.logs === 'string' ? data.logs : '';

    const issue = buildIssue(content.slice(0, MAX_CONTENT), data, logs);
    const res = await github('POST', '/repos/' + REPO + '/issues', { title: issue.title, body: issue.body });
    if (res.status === 201 && res.json && res.json.html_url) {
      return respond(200, { ok: true, url: res.json.html_url, number: res.json.number });
    }
    const detail = (res.json && res.json.message) ? res.json.message : ('HTTP ' + res.status);
    return respond(502, { ok: false, error: '创建反馈失败：' + detail });
  } catch (e) {
    return respond(500, { ok: false, error: '服务异常：' + (e && e.message ? e.message : 'unknown') });
  }
};
