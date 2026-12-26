/**
 * 远程办公：配对链接解析与内嵌 /view 页面地址拼装。
 *
 * 解析在 Rust 侧（src-tauri/src/remote.rs，有单元测试）；这里只做类型、调用和拼 URL。
 * 内嵌页面 = /view.html（public/，由 scripts/sync-remote-view.mjs 从 p2p-screen 同步 + 打补丁），
 * 通过 s=<信令地址> 参数告诉它信令 WebSocket 在哪儿（补丁 A）。
 */

import { invoke } from "@tauri-apps/api/core";

/** Rust 端 PairTarget 的镜像。 */
export interface PairTarget {
  /** 信令 WebSocket 地址（ws:// / wss://…/signal）。 */
  signal_url: string;
  /** 配对地址站点的 origin（http/https），用于展示。 */
  origin: string;
  room: string;
  /** 配对令牌（k=）；可能为空。 */
  token: string;
  /** 访客凭据（g=）；可能为空。 */
  guest: string;
  /** 被控端显示名（n=）；可能为空。 */
  host_name: string;
  /** cloud = 官方信令站点；lan = 局域网；custom = 其它。 */
  kind: "cloud" | "lan" | "custom";
}

/** 解析失败的错误码（与 view-core.js 的 reason 对齐），用于三语文案。 */
export type PairErrorCode =
  | "empty"
  | "bad-url"
  | "bad-scheme"
  | "no-room"
  | "bad-room"
  | "legacy-key"
  | "bad-token"
  | "bad-guest"
  | "bad-signal";

export class PairLinkError extends Error {
  code: PairErrorCode;
  constructor(code: PairErrorCode) {
    super(code);
    this.code = code;
  }
}

/** 解析粘贴的配对地址；失败抛 PairLinkError（code 供 i18n）。 */
export async function parsePairLink(input: string): Promise<PairTarget> {
  try {
    return await invoke<PairTarget>("remote_parse_pair_link", { input });
  } catch (e) {
    throw new PairLinkError(String(e) as PairErrorCode);
  }
}

/**
 * 拼内嵌 /view 页面地址：房间 + 凭据（k 或 g，都给时优先 g——凭据链接是给控制方的正式形态）+ s=<信令地址>。
 * 相对路径：iframe 与主页面同源（Tauri 资产协议 / vite dev server 都适用）。
 */
export function buildViewUrl(target: PairTarget): string {
  const params = new URLSearchParams();
  params.set("r", target.room);
  if (target.guest) params.set("g", target.guest);
  else if (target.token) params.set("k", target.token);
  params.set("s", target.signal_url);
  return `/view.html?${params.toString()}`;
}

/** 试试读系统剪贴板（用户点「粘贴」按钮的手势里才调用）：优先 Tauri WebView 的 navigator.clipboard，Android 上退 PixieAndroid 桥。 */
export async function readClipboardForPaste(): Promise<string> {
  try {
    if (navigator.clipboard && typeof navigator.clipboard.readText === "function") {
      const text = await navigator.clipboard.readText();
      if (text) return text;
    }
  } catch {
    /* 权限被拒 / 非安全上下文：走原生桥 */
  }
  const android = (window as unknown as { PixieAndroid?: { readClipboard?: () => string } }).PixieAndroid;
  try {
    return String(android?.readClipboard?.() ?? "");
  } catch {
    return "";
  }
}
