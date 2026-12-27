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

// ---- 以下为「解码画布 1280 / dontInvert」参数改动的安全面与门槛测试（bench-part1 实测驱动）----

/** 生成 1280×720 的合成相机帧：白底，中央放 QR（pxPerModule 支持小数，按像素中心采样，模拟相机采样）。 */
function renderFrameWithQr(text, pxPerModule, frameW = 1280, frameH = 720) {
  const qr = QRCode.create(text, { errorCorrectionLevel: "M" });
  const size = qr.modules.size;
  const quiet = 4;
  const qrW = Math.round((size + quiet * 2) * pxPerModule);
  const ox = Math.round((frameW - qrW) / 2);
  const oy = Math.round((frameH - qrW) / 2);
  const px = new Uint8ClampedArray(frameW * frameH * 4);
  for (let i = 0; i < frameW * frameH; i++) {
    px[i * 4] = 255;
    px[i * 4 + 1] = 255;
    px[i * 4 + 2] = 255;
    px[i * 4 + 3] = 255;
  }
  for (let y = 0; y < frameH; y++) {
    const my = Math.floor((y - oy) / pxPerModule) - quiet;
    if (my < 0 || my >= size) continue;
    for (let x = 0; x < frameW; x++) {
      const mx = Math.floor((x - ox) / pxPerModule) - quiet;
      if (mx < 0 || mx >= size) continue;
      if (!qr.modules.get(mx, my)) continue;
      const o = (y * frameW + x) * 4;
      px[o] = 0;
      px[o + 1] = 0;
      px[o + 2] = 0;
    }
  }
  return { data: px, width: frameW, height: frameH, modules: size };
}

/** 与桌面端同形态的公网链接（r16 / g16 / k43 / 电脑名），124+ 字符 → 49×49 模块（ECC M）。 */
const benchUrl =
  "https://p2ps.1forgen.site/pair?r=mwutq4cdbcrs5kp3&g=g2twu8nmc0sx7kq5" +
  "&k=wAiUjx2j4Vq709Q6AZs8Qx7R3nBvC5dY1mKp9sT2eFg&n=office-imac";

test("桌面形态链接（r16/g16/k43/名）在 ECC M 下是 49×49 模块", () => {
  assert.equal(benchUrl.length >= 122, true, "链接长度应落在 v8 容量区间");
  const qr = QRCode.create(benchUrl, { errorCorrectionLevel: "M" });
  assert.equal(qr.modules.size, 49);
});

test("dontInvert 能解标准极性码（黑模块白底，attemptBoth→dontInvert 切换的安全面）", () => {
  const { data, width, height } = renderQrToRgba(benchUrl, 4);
  const code = jsQR(data, width, height, { inversionAttempts: "dontInvert" });
  assert.ok(code, "标准极性码在 dontInvert 下应能解码");
  assert.equal(code.data, benchUrl);
});

test("新解码画布（1280 长边、720p 零降采样）在 ~4.5px/模块 可解", () => {
  const { data, width, height } = renderFrameWithQr(benchUrl, 4.5);
  const code = jsQR(data, width, height, { inversionAttempts: "dontInvert" });
  assert.ok(code, "4.5px/模块应能解码（对应码占 720p 帧宽约 20%）");
});

test("反色码（白模块深底）dontInvert 解不出、attemptBoth 能解（反色兜底的存在依据）", () => {
  const { data, width, height } = renderQrToRgba(benchUrl, 4);
  const inv = new Uint8ClampedArray(data.length);
  for (let i = 0; i < data.length; i += 4) {
    inv[i] = 255 - data[i];
    inv[i + 1] = 255 - data[i + 1];
    inv[i + 2] = 255 - data[i + 2];
    inv[i + 3] = 255;
  }
  assert.equal(jsQR(inv, width, height, { inversionAttempts: "dontInvert" }), null);
  const code = jsQR(inv, width, height, { inversionAttempts: "attemptBoth" });
  assert.ok(code, "反色码应被 attemptBoth 兜底解出");
  assert.equal(code.data, benchUrl);
});

test("~2.5px/模块 在理想清晰渲染下也能解（静态图是乐观上界，真实相机门槛更高，以相机基准为准）", () => {
  // 这条与 480 旧画布时代「3.75 解不出」并不矛盾：当时的失败来自浏览器降采样的抗锯齿模糊，
  // 而这里的合成帧是逐模块像素填充的清晰图。真实相机的模糊/噪声会把门槛抬到 ~4px/模块
  // （模拟器相机基准实测），所以结论是：静态清晰图只能验证「参数没改坏」，不能预测真实成功率。
  const { data, width, height } = renderFrameWithQr(benchUrl, 2.5);
  const code = jsQR(data, width, height, { inversionAttempts: "dontInvert" });
  assert.ok(code, "清晰渲染下 2.5px/模块应能解码（乐观上界）");
  assert.equal(code.data, benchUrl);
});
