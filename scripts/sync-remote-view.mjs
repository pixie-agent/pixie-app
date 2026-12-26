#!/usr/bin/env node
// 从 p2p-screen（只读参考仓库）同步 /view 控制页资产到 pixie-app 的 public/，并应用内嵌补丁。
//
//   node scripts/sync-remote-view.mjs           拷贝 VIEW_FILES 清单里的文件并打补丁
//   node scripts/sync-remote-view.mjs --check   只检查：内嵌副本与「上游 + 补丁」不一致就返回 1
//
// 资产布局（URL 路径与上游 VIEW_FILES 表一致，页面不用改）：
//   public/view.html            ← public/view.html（/view 页面本体；内嵌时从 /view.html 打开）
//   public/view/view.css        ← public/view.css
//   public/view/view.js         ← public/view.js
//   public/view/view-core.js    ← src/shared/view-core.js        （补丁 1：s= 信令地址参数、内嵌放行跨站）
//   public/view/view-session.js ← src/shared/view-session.js
//   public/view/shared/*.js     ← src/shared/*.js + signaling/core.js
//   public/remote-view/bridge.js 是本仓库自己的文件（不参与同步）。
//
// 对上游的全部改动（sync 脚本内置、逐字校验上下文，上游一变就会报错）：
//   补丁 A（view-core.js · parseViewSearch）：页面地址多认一个 s=<信令地址> 参数——内嵌时页面
//     与信令站点不同源，没有它信令地址会被推导成 tauri://…/signal。没有 s 或 s 不合法时行为不变。
//   补丁 B（view-core.js · parsePastedTarget）：内嵌时（bridge.js 置 window.__P2PS_EMBED__）
//     放行「换一个配对地址」粘贴任何站点的配对地址（网页版要求与页面同站）。
//   补丁 C（view.html）：在 /view/view.js 之前加载一行 /remote-view/bridge.js，把桌面端同形的
//     两个桥（__p2psDesktopClipboard / window.p2psd）定义进页面。
//
// 上游根目录默认 ~/projects/p2p-screen，可用环境变量 P2P_SCREEN_ROOT 覆盖。
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, '..');
const SRC = process.env.P2P_SCREEN_ROOT
  ? path.resolve(process.env.P2P_SCREEN_ROOT)
  : path.join(os.homedir(), 'projects', 'p2p-screen');
const CHECK = process.argv.includes('--check');

// 与上游 src/shared/view-core.js 的 VIEW_FILES 同一张表（path = 页面用的 URL 路径，file = 上游源文件）。
// 上游改动文件清单时要同步改这里。
const VIEW_FILES = [
  { path: '/view', url: '/view.html', file: 'public/view.html', dest: 'view.html', patch: ['C'] },
  { path: '/view/view.css', url: '/view/view.css', file: 'public/view.css', dest: 'view/view.css' },
  { path: '/view/view.js', url: '/view/view.js', file: 'public/view.js', dest: 'view/view.js' },
  { path: '/view/view-core.js', url: '/view/view-core.js', file: 'src/shared/view-core.js', dest: 'view/view-core.js', patch: ['A', 'B'] },
  { path: '/view/view-session.js', url: '/view/view-session.js', file: 'src/shared/view-session.js', dest: 'view/view-session.js' },
  { path: '/view/shared/keys.js', url: '/view/shared/keys.js', file: 'src/shared/keys.js', dest: 'view/shared/keys.js' },
  { path: '/view/shared/protocol.js', url: '/view/shared/protocol.js', file: 'src/shared/protocol.js', dest: 'view/shared/protocol.js' },
  { path: '/view/shared/filex.js', url: '/view/shared/filex.js', file: 'src/shared/filex.js', dest: 'view/shared/filex.js' },
  { path: '/view/shared/crypto.js', url: '/view/shared/crypto.js', file: 'src/shared/crypto.js', dest: 'view/shared/crypto.js' },
  { path: '/view/shared/srp.js', url: '/view/shared/srp.js', file: 'src/shared/srp.js', dest: 'view/shared/srp.js' },
  { path: '/view/shared/signal-client.js', url: '/view/shared/signal-client.js', file: 'src/shared/signal-client.js', dest: 'view/shared/signal-client.js' },
  { path: '/view/shared/core.js', url: '/view/shared/core.js', file: 'signaling/core.js', dest: 'view/shared/core.js' },
];

// ---- 补丁 ----
// 每个补丁 = { find, replace }。find 必须在上游文件里恰好出现一次；上游措辞一变 sync 就失败，
// 不允许静默漂移（对齐 p2p-screen 自己 view:sync --check 的纪律）。

const PATCH_A = {
  name: 'A：parseViewSearch 认 s=<信令地址>',
  file: 'view/view-core.js',
  find: `  function parseViewSearch(search, pageOrigin) {
    const params = new URLSearchParams(String(search || ''));
    const read = readPairParams((name) => params.get(name));
    if (!read.ok) return read;
    return { ok: true, ...read, signalUrl: wsOrigin(pageOrigin) };
  }`,
  replace: `  function parseViewSearch(search, pageOrigin) {
    const params = new URLSearchParams(String(search || ''));
    const read = readPairParams((name) => params.get(name));
    if (!read.ok) return read;
    // Pixie 内嵌补丁 A（scripts/sync-remote-view.mjs）：内嵌时页面与信令站点不同源，
    // 地址多认一个 s=<信令地址>（必须是合法的 ws(s)://…/signal）；没有 s 或 s 不合法时行为不变。
    const s = String(params.get('s') || '').trim();
    if (s && SIGNAL_RE.test(s)) return { ok: true, ...read, signalUrl: s };
    return { ok: true, ...read, signalUrl: wsOrigin(pageOrigin) };
  }`,
};

const PATCH_B = {
  name: 'B：parsePastedTarget 内嵌放行跨站地址',
  file: 'view/view-core.js',
  find: `    const page = new URL(pageOrigin);
    if (url.host !== page.host) return { ok: false, reason: 'other-site', message: '这个地址指向另一个站点。请在那个地址上把 /pair 换成 /view 打开' };`,
  replace: `    const page = new URL(pageOrigin);
    // Pixie 内嵌补丁 B（scripts/sync-remote-view.mjs）：内嵌页面与配对地址必然不同源，
    // __P2PS_EMBED__（/remote-view/bridge.js 置位）为真时放行任何站点的配对地址。
    const embed = (typeof self !== 'undefined' ? self : globalThis).__P2PS_EMBED__;
    if (!embed && url.host !== page.host) return { ok: false, reason: 'other-site', message: '这个地址指向另一个站点。请在那个地址上把 /pair 换成 /view 打开' };`,
};

const PATCH_C = {
  name: 'C：view.html 加载 bridge.js',
  file: 'view.html',
  find: `  <script src="/view/view.js"></script>`,
  replace: `  <!-- Pixie 内嵌补丁 C（scripts/sync-remote-view.mjs）：剪贴板 / 取文件落盘 / 全屏桥，必须在 view.js 之前定义 -->
  <script src="/remote-view/bridge.js"></script>
  <script src="/view/view.js"></script>`,
};

function applyPatches(relFile, patches, upstreamText) {
  let text = upstreamText;
  for (const patch of patches) {
    const occurrences = text.split(patch.find).length - 1;
    if (occurrences !== 1) {
      throw new Error(
        `补丁 ${patch.name} 的上下文在 ${relFile} 里出现了 ${occurrences} 次（应为 1 次）。上游文件变了：请对照 ${SRC} 人工更新本脚本的补丁。`
      );
    }
    text = text.replace(patch.find, patch.replace);
  }
  return text;
}

function main() {
  if (!fs.existsSync(path.join(SRC, 'package.json'))) {
    console.error(`找不到 p2p-screen 仓库：${SRC}（可用 P2P_SCREEN_ROOT=… 指定）`);
    process.exit(1);
  }

  const destRoot = path.join(ROOT, 'public');
  const problems = [];
  let written = 0;
  let same = 0;
  let bytes = 0;

  for (const entry of VIEW_FILES) {
    const upstreamPath = path.join(SRC, entry.file);
    const destPath = path.join(destRoot, entry.dest);
    let upstream;
    try {
      upstream = fs.readFileSync(upstreamPath, 'utf8');
    } catch (err) {
      problems.push(`读不到上游文件 ${entry.file}：${err.message}`);
      continue;
    }
    const patched = entry.patch ? applyPatches(entry.dest, entry.patch.map((p) => ({ name: p, find: PATCHES[p].find, replace: PATCHES[p].replace, file: PATCHES[p].file })), upstream) : upstream;
    fs.mkdirSync(path.dirname(destPath), { recursive: true });
    if (fs.existsSync(destPath) && fs.readFileSync(destPath, 'utf8') === patched) {
      same += 1;
    } else if (CHECK) {
      problems.push(`${entry.dest} 与「上游 + 补丁」不一致`);
    } else {
      fs.writeFileSync(destPath, patched);
      written += 1;
    }
    bytes += Buffer.byteLength(patched);
  }

  // 额外检查：public/ 下不该有多出来的 /view 资产（表外文件会让内嵌页与上游文件表不一致）。
  const allowed = new Set(VIEW_FILES.map((e) => e.dest));
  const viewDir = path.join(destRoot, 'view');
  const walk = (dir, prefix) => {
    if (!fs.existsSync(dir)) return;
    for (const name of fs.readdirSync(dir)) {
      const full = path.join(dir, name);
      const rel = prefix ? `${prefix}/${name}` : name;
      if (fs.statSync(full).isDirectory()) walk(full, rel);
      else if (!allowed.has(`view/${rel}`) && !allowed.has(`view.html`)) problems.push(`public/view/${rel} 不在同步清单里（会被一起打包）`);
    }
  };
  walk(viewDir, '');

  if (CHECK) {
    if (problems.length) {
      console.error(`✗ 内嵌 /view 资产与「上游 + 补丁」不一致：\n  - ${problems.join('\n  - ')}\n运行 node scripts/sync-remote-view.mjs 重新同步。`);
      process.exit(1);
    }
    console.log(`✓ 内嵌 /view 资产 ${VIEW_FILES.length} 个文件全部与「上游（${path.relative(ROOT, SRC)}）+ 补丁」一致，共 ${bytes} 字节。`);
    return;
  }

  if (problems.length) {
    console.error(`✗ 同步没有完成：\n  - ${problems.join('\n  - ')}`);
    process.exit(1);
  }
  console.log(`✓ /view 页面 ${VIEW_FILES.length} 个文件：${written} 个写入 public/，${same} 个已经一致，共 ${bytes} 字节。补丁：A（s= 参数）、B（内嵌跨站地址）、C（bridge.js）。`);
}

const PATCHES = { A: PATCH_A, B: PATCH_B, C: PATCH_C };

main();
