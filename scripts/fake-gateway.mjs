#!/usr/bin/env node
// fake-gateway.mjs — QA 用假网关：一个进程同时服务「模型端点」和「/v1/search
// 17 场景封套」（story C / PR-A 增补三，事项 114；封套规格来自 model-gateway
// PR #1 的 scripts/mock-search-gateway.mjs，逐字节同形；三码+三裸造为 PO
// 13:10 乙案增补）。
//
// 零依赖，Node 18+。只监听不外连，不会产生任何真实搜索/抓取。
//
// 起法（一条命令，默认场景 ok、端口 8787）：
//   node scripts/fake-gateway.mjs                       # 场景 ok，端口 8787
//   node scripts/fake-gateway.mjs --scenario quota-daily
//   node scripts/fake-gateway.mjs --scenario quota-daily --port 8787 --hang-seconds 30
//   node scripts/fake-gateway.mjs --list                # 列出全部场景
// 场景也可用环境变量：SEARCH_SCENARIO=<name>（--scenario 优先）；
// 挂起时长 SEARCH_HANG_SECONDS（--hang-seconds 优先，默认 30）。
//
// 模拟器/设备把调试包（cfg!(debug_assertions) 假服务档——网关地址是本地
// 占位符、webfetch 额外放行 10.0.2.2；PIXIE_GATEWAY_* 只是 release 档编译期
// 覆盖，见 docs/local-gateway-test-build.md）指到
// http://<宿主机IP>:8787；模拟器内用 http://10.0.2.2:8787。
// webfetch 的网页失败场景不在这里——另起 scripts/fetch-fake-site.mjs
// （假站，默认 8098），两个进程可同跑、端口不同。
//
// ---------------------------------------------------------------------------
// /v1/search 场景 → APP 侧预期（冻结码表；句子只列中文，工具载荷里三语齐备）
//   ok                200 正常 2 条结果            → 成功：模型转述结果
//   ok-empty          200 正常但 results 空       → 成功：诚实说没搜到（非失败）
//   not-found         404 search_route_not_found（总开关关/路由未部署）
//                     → search_unavailable「联网功能当前不可用」（C3-1/C7-a 正造）
//   not-found-bare    404 无 code（旧网关形态）    → search_upstream_error「本次搜索失败，稍后可重试」（兜底造）
//   not-configured    503 search_provider_not_configured → search_unavailable「联网功能当前不可用」
//   rate-limited      429 search_provider_rate_limited   → search_rate_limited「本次搜索失败，稍后可重试」
//   quota-monthly     429 search_quota_exhausted detail=monthly → 「本月联网搜索额度已用完」
//   quota-daily       429 search_quota_exhausted detail=daily   → 「今日联网搜索额度已用完，明天可再用」
//   upstream          502 search_upstream_error   → search_upstream_error「本次搜索失败，稍后可重试」
//   timeout           504 search_timeout          → search_timeout「本次搜索失败，稍后可重试」
//   unauthorized      401 search_key_rejected（鉴权失败合一码：缺/非 gw_/无效/停用/过期）
//                     → search_no_gateway_key「联网需要网关钥匙…」（C3-7b 正造）
//   unauthorized-bare 401 无 code（代理/CDN 杂音） → search_upstream_error「本次搜索失败，稍后可重试」（兜底造）
//   forbidden         403 无 code（真网关不会对 /v1/search 回 403，仅演练兜底呈现）→ search_upstream_error「本次搜索失败，稍后可重试」
//   model-quota       429 search_model_quota_exhausted（模型 token 额度尽）
//                     → search_no_gateway_key「联网需要网关钥匙…」（C3-7c 正造）
//   model-quota-bare  429 无 code（旧网关形态）    → search_upstream_error「本次搜索失败，稍后可重试」（兜底造）
//   bad-json          200 非 JSON HTML            → search_upstream_error「本次搜索失败，稍后可重试」
//   hang              挂起 --hang-seconds（默认 30）后回 200 ok
//                     → APP 侧 websearch 预算是 15000ms，到点本地 abort，归
//                     search_timeout「本次搜索失败，稍后可重试」。默认 30 秒
//                     保证 APP 的 15s 定时器必定先到，避免两个定时器同时到点
//                     导致的时过时不过；要演练网关侧 504 就用 timeout 场景。
//
// 三个新码（search_route_not_found / search_key_rejected /
// search_model_quota_exhausted）是 PO 13:10 乙案：网关侧在
// feat-search-endpoint 之上另行补码（另一仓库），APP 本版先认，两步走互
// 不卡。网关补码落地前，设备上见到的将是 *-bare 形态（第 5 类兜底）。
//
// 每个场景一个进程；换场景 = 换参数重启进程（--scenario <name> 或环境变量
// SEARCH_SCENARIO=<name>；上表左列即启动参数取值）。
// ---------------------------------------------------------------------------
//
// 其余端点沿用既有假服务行为（不变）：
//   GET  /v1/models   模型列表（MOCK_MODELS 逗号分隔；MODELS_DELAY_SECS 延迟）
//   GET  /v1/me       额度快照（ME_STATUS / ME_MESSAGE / ME_USED / ME_REMAINING 注入）
//   POST /v1/keys     自助领钥匙，固定回 {"key":"gw_qa_local_001"}
//   POST /v1/messages Anthropic SSE 流式回复；EXPECTED_KEY 校验 x-api-key；
//                     MESSAGES_FAIL_STATUS/MESSAGES_FAIL_MESSAGE 注入失败状态
//   GET  /health      探活 {"ok":true}
//
// 让模型发起 websearch/webfetch（驱动 story C 工具链路）：在 APP 对话里说
//   「帮我 [websearch:今天的新闻]」或「抓取 [webfetch:http://10.0.2.2:8098/403]」
// 假模型会回一个对应 tool_use；APP 真正执行工具（websearch 打回本进程的
// /v1/search 按当前场景作答；webfetch 直接去抓目标地址——真实网络或上面的假站），
// 下一轮带 tool_result 回来时假模型回一条「（假服务回执）」引用结果开头，
// 方便在气泡里核对载荷。
// 也支持 [text:自定义回复] 覆盖默认回复、[pace=毫秒] 调 SSE 事件间隔
// （默认 150ms）。指令只看最后一条用户消息；一条消息只取第一条指令。
//
// 取证：每条 /v1/messages 请求的完整 prompt（system＋每条消息、每个块的全文）
// 都逐行打进 stdout，不截断——QA 取证以日志为准。/v1/search 也整条打印 query。

import http from "node:http";

// ---- CLI / 环境变量 --------------------------------------------------------

const args = process.argv.slice(2);
let scenario = process.env.SEARCH_SCENARIO || "ok";
let port = Number(process.env.PORT || 8787);
let hangSeconds = Number(process.env.SEARCH_HANG_SECONDS || 30);

for (let i = 0; i < args.length; i += 1) {
  if (args[i] === "--scenario" && args[i + 1]) scenario = args[++i];
  else if (args[i] === "--port" && args[i + 1]) port = Number(args[++i]);
  else if (args[i] === "--hang-seconds" && args[i + 1]) hangSeconds = Number(args[++i]);
}

if (!Number.isFinite(hangSeconds) || hangSeconds < 0) hangSeconds = 30;

// ---- 既有假服务的旋钮（沿用 mock.py 命名与默认值）--------------------------

const EXPECTED_KEY = process.env.EXPECTED_KEY || "";
const MODELS = (process.env.MOCK_MODELS || "mock-model-a,mock-model-b,mock-model-c")
  .split(",").map((m) => m.trim()).filter(Boolean);
const MODELS_DELAY = Number(process.env.MODELS_DELAY_SECS || 0);
const MESSAGES_FAIL_STATUS = Number(process.env.MESSAGES_FAIL_STATUS || 0);
const MESSAGES_FAIL_MESSAGE = process.env.MESSAGES_FAIL_MESSAGE || "mock injected failure";
const ME_STATUS = Number(process.env.ME_STATUS || 200);
const ME_MESSAGE = process.env.ME_MESSAGE || "mock injected me failure";
const ME_USED = Number(process.env.ME_USED || 1000);
const ME_REMAINING = Number(process.env.ME_REMAINING || 199000);
const REPLY_TEXT = process.env.REPLY_TEXT || "好的，这是来自假网关的回复。";

function log(message) {
  console.log(`[fake-gw] ${message}`);
}

// ---- /v1/search 17 场景封套（六码造逐字节同 PR-G 规格；三新码为乙案）-------

// 与真实网关成功响应同形（无包装层——见网关 normalizeSearchResults）。
const OK_BODY = {
  query: "cloudflare workers",
  results: [
    {
      title: "Example result",
      url: "https://example.com/a",
      snippet: "short snippet text",
      content: null,
      score: 0.87,
      published_at: "2026-01-02",
    },
    {
      title: "Second result",
      url: "https://example.com/b",
      snippet: "another snippet",
      content: null,
      score: 0.42,
      published_at: null,
    },
  ],
  provider: "tavily",
  credits_used: 1,
};

function searchError(status, type, code, message, opts = {}) {
  const error = { type, message };
  if (code) error.code = code;
  if (code) error.retryable = opts.retryable === true;
  if (opts.detail) error.detail = opts.detail;
  return { status, body: { type: "error", error } };
}

const SCENARIOS = {
  ok: { status: 200, body: OK_BODY },
  "ok-empty": { status: 200, body: { ...OK_BODY, results: [] } },
  "not-found": searchError(404, "not_found_error", "search_route_not_found", "Not found: POST /v1/search"),
  "not-found-bare": searchError(404, "not_found_error", null, "Not found: POST /v1/search"),
  "not-configured": searchError(503, "api_error", "search_provider_not_configured", "Search provider is not configured", { retryable: false }),
  "rate-limited": searchError(429, "rate_limit_error", "search_provider_rate_limited", "Search provider is rate limited; retry later", { retryable: true }),
  "quota-monthly": searchError(429, "rate_limit_error", "search_quota_exhausted", "Monthly search budget exhausted; availability restores after a gateway-side budget increase or the month rolls over", { retryable: false, detail: "monthly" }),
  "quota-daily": searchError(429, "rate_limit_error", "search_quota_exhausted", "This key reached its daily search limit", { retryable: false, detail: "daily" }),
  upstream: searchError(502, "api_error", "search_upstream_error", "Search upstream error (HTTP 503)", { retryable: true }),
  timeout: searchError(504, "api_error", "search_timeout", "Search upstream timed out; retry later", { retryable: true }),
  unauthorized: searchError(401, "authentication_error", "search_key_rejected", "Invalid, disabled or expired API key"),
  "unauthorized-bare": searchError(401, "authentication_error", null, "Invalid, disabled or expired API key"),
  forbidden: searchError(403, "permission_error", null, "Forbidden"),
  "model-quota": searchError(429, "rate_limit_error", "search_model_quota_exhausted", "这把钥匙的额度用完了"),
  "model-quota-bare": searchError(429, "rate_limit_error", null, "这把钥匙的额度用完了"),
  "bad-json": { status: 200, raw: "<html><body>this is not json</body></html>", contentType: "text/html; charset=utf-8" },
  hang: { hangMs: Math.max(0, Math.round(hangSeconds * 1000)), then: { status: 200, body: OK_BODY } },
};

if (args.includes("--list") || !SCENARIOS[scenario]) {
  console.error("Usage: node scripts/fake-gateway.mjs [--scenario <name>] [--port 8787] [--hang-seconds 30]");
  console.error("       node scripts/fake-gateway.mjs --list   (default scenario: ok)");
  console.error("\nScenarios (env: SEARCH_SCENARIO, SEARCH_HANG_SECONDS):");
  for (const [name, s] of Object.entries(SCENARIOS)) {
    const preview = s.hangMs !== undefined
      ? `hangs ${s.hangMs}ms then ${s.then.status}`
      : `${s.status} ${s.raw ? "(non-JSON html)" : JSON.stringify(s.body).slice(0, 110)}`;
    console.error(`  ${name.padEnd(16)} ${preview}`);
  }
  process.exit(!SCENARIOS[scenario] ? 1 : 0);
}
const chosen = SCENARIOS[scenario];

// ---- HTTP 骨架 -------------------------------------------------------------

const CORS_HEADERS = {
  "access-control-allow-origin": "*",
  "access-control-allow-methods": "POST, GET, OPTIONS",
  "access-control-allow-headers": "Content-Type, x-api-key, authorization",
};

function sendJson(res, status, payload, extra = {}) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    ...CORS_HEADERS,
    "content-type": "application/json; charset=utf-8",
    "cache-control": "no-store",
    "content-length": Buffer.byteLength(body),
    ...extra,
  });
  res.end(body);
}

function sendRaw(res, status, body, contentType) {
  res.writeHead(status, {
    ...CORS_HEADERS,
    "content-type": contentType,
    "cache-control": "no-store",
    "content-length": Buffer.byteLength(body),
  });
  res.end(body);
}

function readBody(req) {
  return new Promise((resolve) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}"));
      } catch {
        resolve({});
      }
    });
    req.on("error", () => resolve({}));
  });
}

function authorized(req) {
  if (!EXPECTED_KEY) return true;
  return (req.headers["x-api-key"] || "") === EXPECTED_KEY;
}

function unauthorized(res) {
  sendJson(res, 401, {
    type: "error",
    error: { type: "authentication_error", message: "invalid x-api-key" },
  });
}

// ---- 完整 prompt 日志（取证用，不截断）--------------------------------------

function blockText(block) {
  if (block.type === "text") return `text: ${block.text}`;
  if (block.type === "tool_use") {
    return `tool_use ${block.name} id=${block.id}: ${JSON.stringify(block.input)}`;
  }
  if (block.type === "tool_result") {
    const inner = typeof block.content === "string" ? block.content : JSON.stringify(block.content);
    return `tool_result id=${block.tool_use_id} is_error=${Boolean(block.is_error)}: ${inner}`;
  }
  return `${block.type}: ${JSON.stringify(block)}`;
}

function logPrompt(body) {
  const tools = Array.isArray(body.tools) ? body.tools.map((t) => t.name).join(",") : "";
  log(`POST /v1/messages model=${body.model ?? "<absent>"} tools=[${tools}]`);
  const system = body.system;
  if (typeof system === "string" && system) {
    log(`  system: ${system}`);
  } else if (Array.isArray(system)) {
    for (const block of system) log(`  system ${blockText(block)}`);
  }
  const messages = Array.isArray(body.messages) ? body.messages : [];
  messages.forEach((m, i) => {
    if (typeof m.content === "string") {
      log(`  prompt[${i}] ${m.role}: ${m.content}`);
    } else if (Array.isArray(m.content)) {
      for (const block of m.content) log(`  prompt[${i}] ${m.role} ${blockText(block)}`);
    } else {
      log(`  prompt[${i}] ${m.role}: <empty content>`);
    }
  });
}

// ---- /v1/messages：指令解析与 SSE 流 ----------------------------------------

function textOfBlocks(content) {
  if (typeof content === "string") return content;
  if (!Array.isArray(content)) return "";
  return content.filter((b) => b.type === "text").map((b) => b.text).join("\n");
}

function lastMessageOf(messages, role) {
  for (let i = messages.length - 1; i >= 0; i -= 1) if (messages[i].role === role) return messages[i];
  return null;
}

function hasToolResult(message) {
  return Array.isArray(message?.content) && message.content.some((b) => b.type === "tool_result");
}

// `[websearch:查询词]` / `[webfetch:URL]` / `[text:回复]` / `[pace=毫秒]`
// （冒号全半角都收；一条只取第一处匹配）。
function findDirective(text, names) {
  const re = new RegExp(`\\[(${names.join("|")})[:：]([^\\]]*)\\]`);
  const m = text.match(re);
  return m ? m[1] : null;
}

function findDirectiveArg(text, name) {
  const m = text.match(new RegExp(`\\[${name}[:：]([^\\]]*)\\]`));
  return m ? m[1].trim() : "";
}

function declaredTools(body) {
  const names = new Set();
  for (const t of Array.isArray(body.tools) ? body.tools : []) names.add(t.name);
  return names;
}

function streamReply(res, body, { text, toolUse }) {
  const paceMs = (() => {
    const t = textOfBlocks(lastMessageOf(body.messages ?? [], "user").content);
    const m = t.match(/\[pace=(\d+)\]/);
    return m ? Math.min(Number(m[1]) || 0, 5000) : 150;
  })();
  res.writeHead(200, {
    ...CORS_HEADERS,
    "content-type": "text/event-stream",
    "cache-control": "no-cache",
    connection: "close",
  });
  let index = 0;
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

  const event = (name, data) => {
    res.write(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`);
  };

  (async () => {
    event("message_start", {
      type: "message_start",
      message: {
        id: `msg_fake_${Date.now()}`, type: "message", role: "assistant",
        content: [], usage: { input_tokens: 3, output_tokens: 1 },
      },
    });
    await sleep(paceMs);
    if (text) {
      event("content_block_start", { type: "content_block_start", index, content_block: { type: "text", text: "" } });
      await sleep(paceMs);
      event("content_block_delta", { type: "content_block_delta", index, delta: { type: "text_delta", text } });
      await sleep(paceMs);
      event("content_block_stop", { type: "content_block_stop", index });
      index += 1;
      await sleep(paceMs);
    }
    if (toolUse) {
      event("content_block_start", {
        type: "content_block_start", index,
        content_block: { type: "tool_use", id: toolUse.id, name: toolUse.name, input: {} },
      });
      await sleep(paceMs);
      event("content_block_delta", {
        type: "content_block_delta", index,
        delta: { type: "input_json_delta", partial_json: JSON.stringify(toolUse.input) },
      });
      await sleep(paceMs);
      event("content_block_stop", { type: "content_block_stop", index });
      index += 1;
      await sleep(paceMs);
    }
    event("message_delta", {
      type: "message_delta",
      delta: { stop_reason: toolUse ? "tool_use" : "end_turn", stop_sequence: null },
      usage: { output_tokens: 6 },
    });
    event("message_stop", { type: "message_stop" });
    res.end();
  })().catch(() => {
    // APP 中途断开（超时/取消）时的写失败：安静收场。
    try { res.end(); } catch { /* already gone */ }
  });
}

async function handleMessages(req, res) {
  const body = await readBody(req);
  logPrompt(body);
  if (!authorized(req)) return unauthorized(res);
  if (MESSAGES_FAIL_STATUS) {
    log(`POST /v1/messages -> injected ${MESSAGES_FAIL_STATUS}`);
    return sendJson(res, MESSAGES_FAIL_STATUS, {
      type: "error",
      error: { type: "mock_injected_error", message: MESSAGES_FAIL_MESSAGE },
    });
  }

  const messages = Array.isArray(body.messages) ? body.messages : [];
  const last = messages[messages.length - 1];

  // 1) 工具回执轮：假模型引用收到的结果开头（QA 在气泡里核对载荷）。
  if (hasToolResult(last)) {
    const blocks = Array.isArray(last.content) ? last.content : [];
    const lines = [];
    for (const b of blocks.filter((x) => x.type === "tool_result")) {
      const inner = typeof b.content === "string" ? b.content : JSON.stringify(b.content);
      lines.push(`（假服务回执）工具结果${b.is_error ? "（错误）" : ""}开头：${inner.slice(0, 500)}`);
    }
    return streamReply(res, body, { text: lines.join("\n\n") || "（假服务回执）收到空工具结果。", toolUse: null });
  }

  // 2) 指令轮：按最后一条用户消息的第一条指令决定动作。
  const userText = textOfBlocks(lastMessageOf(messages, "user").content);
  const tools = declaredTools(body);
  const directive = findDirective(userText, ["websearch", "webfetch", "text"]);

  if (directive === "websearch" || directive === "webfetch") {
    if (!tools.has(directive)) {
      return streamReply(res, body, {
        text: `（假服务）本回合没有声明 ${directive} 工具，无法发起调用。`,
        toolUse: null,
      });
    }
    const arg = findDirectiveArg(userText, directive);
    return streamReply(res, body, {
      text: "",
      toolUse: {
        id: `toolu_fake_${Date.now()}`,
        name: directive,
        input: directive === "websearch" ? { query: arg } : { url: arg },
      },
    });
  }
  if (directive === "text") {
    return streamReply(res, body, { text: findDirectiveArg(userText, "text") || REPLY_TEXT, toolUse: null });
  }
  return streamReply(res, body, { text: REPLY_TEXT, toolUse: null });
}

// ---- 服务器 ----------------------------------------------------------------

const server = http.createServer(async (req, res) => {
  // APP 超时/取消后断开：后续写会报错，这里吞掉，别让进程崩。
  res.on("error", () => {});
  const path = (req.url || "/").split("?")[0].replace(/\/+$/, "") || "/";

  if (req.method === "OPTIONS") {
    res.writeHead(204, CORS_HEADERS);
    res.end();
    return;
  }

  // 17 场景封套：只挂在 /v1/search 上，其余端点行为不变。
  if (path === "/v1/search") {
    log(`${req.method} /v1/search -> scenario "${scenario}"`);
    const body = await readBody(req);
    // 整条打印，QA 可核对 APP 实际发出的查询词（含 ≤400 字符截断后的形态）。
    log(`  search query (${typeof body.query === "string" ? body.query.length : 0} chars): ${body.query ?? "<absent>"}`);
    log(`  bearer: ${req.headers.authorization ? "present" : "absent"}`);
    if (chosen.hangMs !== undefined) {
      log(`  hanging ${chosen.hangMs}ms (APP budget 15000ms fires first -> local search_timeout)`);
      setTimeout(() => respondSearch(res, chosen.then), chosen.hangMs);
      return;
    }
    respondSearch(res, chosen);
    return;
  }

  if (req.method === "GET" && (path === "/health" || path === "/")) {
    sendJson(res, 200, { ok: true, service: "fake-gateway", scenario, endpoints: ["/v1/models", "/v1/messages", "/v1/me", "/v1/keys", "/v1/search"] });
    return;
  }

  if (req.method === "GET" && path === "/v1/models") {
    if (!authorized(req)) return unauthorized(res);
    if (MODELS_DELAY > 0) log(`GET /v1/models sleeping ${MODELS_DELAY}s (timeout drill)`);
    const reply = () => sendJson(res, 200, { data: MODELS.map((m) => ({ id: m, type: "model", display_name: m })) });
    if (MODELS_DELAY > 0) setTimeout(reply, MODELS_DELAY * 1000);
    else reply();
    return;
  }

  if (req.method === "GET" && path === "/v1/me") {
    if (!authorized(req)) return unauthorized(res);
    if (ME_STATUS !== 200) {
      log(`GET /v1/me -> injected ${ME_STATUS}`);
      return sendJson(res, ME_STATUS, { type: "error", error: { type: "mock_injected_error", message: ME_MESSAGE } });
    }
    log(`GET /v1/me -> 200 (used=${ME_USED}, remaining=${ME_REMAINING})`);
    return sendJson(res, 200, {
      key_mask: "gw_qa_local_****",
      quota_tokens: 200000,
      used: ME_USED,
      remaining: ME_REMAINING,
      expires_at: null,
      disabled: false,
      expired: false,
      sales_enabled: false,
    });
  }

  if (req.method === "POST" && path === "/v1/keys") {
    const body = await readBody(req);
    log(`POST /v1/keys name=${body.name ?? "<absent>"} -> gw_qa_local_001`);
    return sendJson(res, 200, { key: "gw_qa_local_001" });
  }

  if (req.method === "POST" && path === "/v1/messages") {
    return handleMessages(req, res);
  }

  sendJson(res, 404, { type: "error", error: { type: "not_found_error", message: `Not found: ${req.method} ${path}` } });
});

function respondSearch(res, s) {
  if (s.raw) return sendRaw(res, s.status, s.raw, s.contentType);
  sendJson(res, s.status, s.body);
}

// APP 断开（超时/取消）后 res 已不可写：吞掉写错误，别让进程崩。
server.on("clientError", (_err, socket) => {
  try { socket.end("HTTP/1.1 400 Bad Request\r\n\r\n"); } catch { /* gone */ }
});

server.listen(port, "0.0.0.0", () => {
  log(`listening on 0.0.0.0:${port}  scenario="${scenario}"`);
  log(`models=${JSON.stringify(MODELS)} expected_key=${EXPECTED_KEY ? "<set>" : "<any>"}`);
  log(`hang=${hangSeconds}s  try: curl -s -X POST http://127.0.0.1:${port}/v1/search -H 'content-type: application/json' -d '{"query":"测试"}'`);
});
