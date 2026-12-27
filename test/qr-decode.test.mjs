/**
 * 扫码识别逻辑单元测试：验证「二维码图片 → jsQR 解码 → 原文」这一段新增逻辑。
 *
 * 方法：用 qrcode 库生成二维码模块矩阵（与电脑端一致的纯 URL 内容：qrcode::QrCode 编码 URL 字节），
 * 自己渲染成 RGBA 位图（白底黑模块 + 4 模块静区，等比放大），喂给真实打包使用的 jsQR 解码。
 * 这样测的是「真实解码库对真实二维码位图的识别」，不 mock 解码器。
 *
 * 内容三类：
 *  1. 局域网配对链接 http://<ip>:<port>/pair?r=…&k=…&n=…
 *  2. 公网配对链接 https://<base>/pair?r=…&g=…&k=…&n=…
 *  3. 不是配对链接的内容（解码应原样返回文本，由现有 remote_parse_pair_link 判定并提示「这不是配对二维码」）
 * 另测：没有二维码的位图 → 解码返回 null（不误报）。
 *
 * 配对链接本身的合法性（17 个 Rust 单测覆盖的 remote_parse_pair_link）不在本文件范围。
 *
 * 运行：npm run test:qr（node --test）
 */

import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import jsQR from "jsqr";

const require = createRequire(import.meta.url);
const QRCode = require("qrcode");

/** 把 qrcode 的模块矩阵渲染成 RGBA 位图（白底黑模块，四周 4 模块静区，每模块 scale 像素）。 */
function renderQrToRgba(text, scale = 4) {
  const qr = QRCode.create(text, { errorCorrectionLevel: "M" });
  const size = qr.modules.size;
  const quiet = 4;
  const dim = (size + quiet * 2) * scale;
  const px = new Uint8ClampedArray(dim * dim * 4);
  // 白底
  for (let i = 0; i < dim * dim; i++) {
    px[i * 4 + 0] = 255;
    px[i * 4 + 1] = 255;
    px[i * 4 + 2] = 255;
    px[i * 4 + 3] = 255;
  }
  // 黑模块
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      if (!qr.modules.get(x, y)) continue;
      for (let dy = 0; dy < scale; dy++) {
        for (let dx = 0; dx < scale; dx++) {
          const ix = (quiet + x) * scale + dx;
          const iy = (quiet + y) * scale + dy;
          const o = (iy * dim + ix) * 4;
          px[o + 0] = 0;
          px[o + 1] = 0;
          px[o + 2] = 0;
          px[o + 3] = 255;
        }
      }
    }
  }
  return { data: px, width: dim, height: dim };
}

/** 无二维码的均匀灰图（jsQR 应返回 null）。 */
function plainNoiseRgba(dim = 240) {
  const px = new Uint8ClampedArray(dim * dim * 4);
  for (let i = 0; i < dim * dim; i++) {
    const v = (i * 7) % 256;
    px[i * 4 + 0] = v;
    px[i * 4 + 1] = v;
    px[i * 4 + 2] = v;
    px[i * 4 + 3] = 255;
  }
  return { data: px, width: dim, height: dim };
}

function decode(text) {
  const { data, width, height } = renderQrToRgba(text);
  return jsQR(data, width, height, { inversionAttempts: "attemptBoth" });
}

test("局域网配对链接二维码解码为原文", () => {
  // 形态与电脑端 remote_host_pair_info 一致：http://<LAN-IP>:<port>/pair?r=<room>&k=<token>&n=<name>
  const lan =
    "http://192.168.1.20:18990/pair?r=mwutq4cdbcrs5kp3hbry&k=wAiUjx2j4Vq709Q6AZs8Q&n=" +
    encodeURIComponent("书房-工作站");
  const code = decode(lan);
  assert.ok(code, "应能解码出局域网配对二维码");
  assert.equal(code.data, lan);
});

test("公网配对链接二维码解码为原文", () => {
  // 形态与电脑端 cloud.pair_url 一致：https://<base>/pair?r=<room>&g=<guest>&k=<token>&n=<name>
  const cloud =
    "https://p2ps.1forgen.site/pair?r=mwutq4cdbcrs5kp3hbry&g=g-9f27c1&k=wAiUjx2j4Vq709Q6AZs8Q&n=" +
    encodeURIComponent("office-imac");
  const code = decode(cloud);
  assert.ok(code, "应能解码出公网配对二维码");
  assert.equal(code.data, cloud);
});

test("不是配对链接的内容解码后原样返回（交由现有解析器判定并提示）", () => {
  const text = "hello world 这不是配对链接";
  const code = decode(text);
  assert.ok(code, "普通内容二维码应能解码");
  assert.equal(code.data, text);
  assert.equal(/[?&]r=/.test(code.data), false, "内容不含房间参数——后续 remote_parse_pair_link 会拒绝并提示「这不是配对二维码」");
});

test("没有二维码的位图解码返回 null（不误报）", () => {
  const { data, width, height } = plainNoiseRgba();
  const code = jsQR(data, width, height, { inversionAttempts: "attemptBoth" });
  assert.equal(code, null);
});
