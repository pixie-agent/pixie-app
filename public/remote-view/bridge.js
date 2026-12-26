// Pixie 远程办公：内嵌 /view 页面与 APP 之间的桥（本仓库自己的文件，不参与上游同步）。
//
// 页面（public/view.html，与 p2p-screen 同源同步）本来只认桌面端 Electron preload 暴露的两个桥
// （viewer-preload.js）：
//   · window.__p2psDesktopClipboard = { readText(): Promise<string>, writeText(text): Promise<void> }
//     —— 「粘贴到电脑」按钮在人点下时才读剪贴板；
//   · window.p2psd = { desktop: true, downloadsPath(), saveBegin(id,name,size), saveData(id,bytes),
//     saveEnd(id), saveFail(id,reason) } —— 「从电脑取文件」把字节交给原生落盘；
//     页面用它存在与否判断桌面能力（声明 files 扩展、显示「从电脑取文件…」按钮）。
//
// 这里在页面自己的 window 上定义同样形状的两个桥，实现转发到宿主 Activity 暴露的
// window.PixieAndroid（Android：MainActivity.kt 的 @JavascriptInterface；桌面冒烟测试：测试桩）。
// PixieAndroid 在主 frame（React 页面）上，iframe 里经 window.parent（同源）拿到。
// 另置 window.__P2PS_EMBED__ = true：view-core.js 的内嵌补丁 B 据此放行「换一个配对地址」。
//
// 剪贴板只在用户点「粘贴到电脑」时经桥读（页面自己的行为），落盘只写 APP 自己的外部目录
// （Android/data/<pkg>/files/RemoteOffice/），都不动其它权限。
(function () {
  'use strict';

  // 内嵌标记：无论有没有原生层都要置（补丁 B 按它放行跨站配对地址；浏览器里直接打开页面也一样）。
  try {
    (typeof self !== 'undefined' ? self : globalThis).__P2PS_EMBED__ = true;
  } catch (e) { /* 极端环境：放弃标记，页面退回网页版行为 */ }

  function nativeBridge() {
    try {
      var top = window.parent && window.parent !== window ? window.parent : window;
      return top.PixieAndroid || window.PixieAndroid || null;
    } catch (e) {
      return null;
    }
  }

  // 通知宿主页面（React 覆盖层）：文件存好了 / 有提示要显示。宿主按需展示自己的 i18n 文案。
  function postToHost(type, data) {
    try {
      var top = window.parent && window.parent !== window ? window.parent : window;
      if (top && top !== window) top.postMessage({ source: 'pixie-remote-view', type: type, data: data || null }, '*');
    } catch (e) { /* 宿主不在就算了 */ }
  }

  var native = nativeBridge();
  if (!native || typeof native.readClipboard !== 'function') return; // 没有原生层：不定义桥，页面按网页版行为走

  // 跨 realm 传来的 bytes 一定是 Uint8Array 形状的对象；为了过 @JavascriptInterface（只收字符串）
  // 转成标准 base64。上游一块 6000 字节，这里 32KB 一段拼字符串，避免 apply 爆栈。
  function bytesToBase64(bytes) {
    var str = '';
    var STEP = 0x8000;
    for (var i = 0; i < bytes.length; i += STEP) {
      str += String.fromCharCode.apply(null, bytes.subarray(i, Math.min(i + STEP, bytes.length)));
    }
    return btoa(str);
  }

  function parseJson(text) {
    try {
      return JSON.parse(text);
    } catch (e) {
      return { ok: false, code: 'io' };
    }
  }

  window.__p2psDesktopClipboard = {
    readText: function () {
      return Promise.resolve(String(native.readClipboard() || ''));
    },
    writeText: function (text) {
      native.writeClipboard(String(text == null ? '' : text));
      return Promise.resolve();
    },
  };

  window.p2psd = {
    desktop: true,
    downloadsPath: function () {
      return Promise.resolve(String(native.downloadsPath() || ''));
    },
    // 返回 { ok: true, name } / { ok: false, code }，与桌面端主进程的形状一致（view.js beginIncoming）。
    saveBegin: function (id, name, size) {
      var r = parseJson(native.saveFileBegin(String(id), String(name == null ? '' : name), Number(size) || 0));
      return Promise.resolve(r);
    },
    // 返回 { ok: true, received: 累计字节数 } / { ok: false, code }。
    saveData: function (id, bytes) {
      var b64;
      try {
        b64 = bytesToBase64(bytes);
      } catch (e) {
        return Promise.resolve({ ok: false, code: 'io' });
      }
      return Promise.resolve(parseJson(native.saveFileChunk(String(id), b64)));
    },
    saveEnd: function (id) {
      var r = parseJson(native.saveFileEnd(String(id)));
      if (r && r.ok && r.name) postToHost('file-saved', { name: r.name });
      return Promise.resolve(r);
    },
    saveFail: function (id, reason) {
      try {
        native.saveFileFail(String(id), String(reason == null ? '' : reason).slice(0, 64));
      } catch (e) { /* 清理失败也无所谓 */ }
      return Promise.resolve();
    },
  };
})();
