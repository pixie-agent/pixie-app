#!/usr/bin/env node
// fetch-fake-site.mjs — QA 本机造 webfetch 各种失败情形的假站（story C / PR-A）。
//
// 起法（QA 自己起，脚本零依赖，Node 18+ 自带 http 即可）：
//   node scripts/fetch-fake-site.mjs [端口]     # 默认 8098
// 起好后一个进程同时服务下面所有场景；在 APP 里让模型 webfetch 对应地址即可。
//
// 模拟器里访问宿主机：地址用 http://10.0.2.2:<端口>/…。
// 注意：10.0.2.2 只在调试包被放行（PIXIE_GATEWAY_* 编译期假服务指向生效的包）；
// 正式包按 10.0.0.0/8 内网段照拒。其余内网段任何包都拒。
//
// 场景与预期（场景即路径，起一次全都有）：
//   /slow    睡 25 秒才回 200      → APP 20s 预算先到 → fetch_timeout「抓取网页超时，稍后可重试」
//   /403     403                   → fetch_http_error「目标网页返回了 HTTP 403，无法抓取」
//   /404     404                   → fetch_http_error「目标网页返回了 HTTP 404，无法抓取」
//   /500     500                   → fetch_http_error「目标网页返回了 HTTP 500，无法抓取」
//   /empty   200 text/html 空体    → fetch_empty「该网页没有可返回的正文」
//   /image   200 image/png         → fetch_content_rejected「该地址不是可读的网页」
//   /long    200 text/html 约1.5MB → 抓到了但超限：正常返回并注明已截断（非失败）
//   /json    200 application/json  → 正常返回（白名单正向对照）
//   /text    200 text/plain        → 正常返回（白名单正向对照）
//   /        索引页，列出以上全部地址
//
// 「域名解析到内网地址」变体（不用假站，靠公网域名解析到环回）：
//   抓 http://localtest.me:<端口>/403  → localtest.me 是公网域名、A 记录指 127.0.0.1
//     → 命中「解析后环回拒」fetch_forbidden_target「该地址不允许抓取」。
//     调试口子只放行 10.0.2.2，127.0.0.1 照拒，互不干扰。
// 「DNS 失败」变体：抓 http://dns-fail.invalid/ → .invalid 顶层域保证不存在
//   → fetch_network「抓取网页失败，可检查网络后重试」。
// 「链接无效」变体：让模型抓 ftp://example.com/x 或 "not a url" → fetch_invalid_url。
//
// 步骤（每条一轮对话）：
//   1. 电脑上起本脚本：node scripts/fetch-fake-site.mjs 8098
//   2. 模拟器里对助手说：「帮我抓取 http://10.0.2.2:8098/403 看看内容」
//      （其余场景换路径；预期见上表，模型应原样转述工具给它的用户面句子）
//   3. 变体场景直接用 localtest.me / .invalid 地址，无需换端口。

import http from "node:http";

const port = Number(process.argv[2] || 8098);

// 1x1 透明 PNG（base64），只当占位字节用，测试只看 content-type。
const PNG_1X1 = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==",
  "base64",
);

// 约 1.5MB 的可读文本：同时超过 ~1MB 字节与 2.4 万字符两条截断线。
const LONG_TEXT = "0123456789".repeat(150_000);

const SCENARIOS = {
  "/slow": (res) => {
    setTimeout(() => {
      res.writeHead(200, { "content-type": "text/html; charset=utf-8" });
      res.end("<html><body>终于睡着了 25 秒后醒来的正文</body></html>");
    }, 25_000);
  },
  "/403": (res) => {
    res.writeHead(403, { "content-type": "text/html" });
    res.end("<html><body>403 fake</body></html>");
  },
  "/404": (res) => {
    res.writeHead(404, { "content-type": "text/html" });
    res.end("<html><body>404 fake</body></html>");
  },
  "/500": (res) => {
    res.writeHead(500, { "content-type": "text/html" });
    res.end("<html><body>500 fake</body></html>");
  },
  "/empty": (res) => {
    res.writeHead(200, { "content-type": "text/html; charset=utf-8" });
    res.end("");
  },
  "/image": (res) => {
    res.writeHead(200, { "content-type": "image/png" });
    res.end(PNG_1X1);
  },
  "/long": (res) => {
    res.writeHead(200, {
      "content-type": "text/html; charset=utf-8",
      "content-length": Buffer.byteLength(LONG_TEXT),
    });
    res.end(LONG_TEXT);
  },
  "/json": (res) => {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ok: true, note: "白名单正向对照" }));
  },
  "/text": (res) => {
    res.writeHead(200, { "content-type": "text/plain" });
    res.end("白名单正向对照 text/plain");
  },
};

const server = http.createServer((req, res) => {
  // APP 超时（/slow 25s > 20s 预算）或取消时客户端会断开，别让 ECONNRESET 掉进程。
  res.on("error", () => {});
  const path = (req.url || "/").split("?")[0];
  const handler = SCENARIOS[path];
  if (handler) return handler(res);
  // 未知路径（含 /）：索引页。
  const links = Object.keys(SCENARIOS)
    .map((p) => `<li><a href="${p}">${p}</a></li>`)
    .join("");
  res.writeHead(200, { "content-type": "text/html; charset=utf-8" });
  res.end(
    `<html><body><h1>fetch 假站</h1><ul>${links}</ul></body></html>`,
  );
});

server.listen(port, () => {
  const lines = [
    `fetch 假站已起：0.0.0.0:${port}（模拟器里用 10.0.2.2:${port} 访问宿主机）`,
    ...Object.keys(SCENARIOS).map((p) => `  http://10.0.2.2:${port}${p}`),
    `  变体：http://localtest.me:${port}/403（解析到 127.0.0.1 → 拒）`,
    `  变体：http://dns-fail.invalid/（DNS 失败 → fetch_network）`,
    `停：Ctrl+C`,
  ];
  console.log(lines.join("\n"));
});
