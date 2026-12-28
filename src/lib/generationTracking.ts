/**
 * 故事 A：生成期间后台保活的前端驱动（Android 专用，其余平台全部为空操作）。
 *
 * 结构（见 design spec §4 / 决策文档）：
 *  - `generationTracker`：按会话记一笔「这路生成还在跑」，驱动原生
 *    GenerationForegroundService 的计数器——第一路开始 `startGenerationTracking`，
 *    最后一路结束 `stopGenerationTracking`。begin/finish 都按会话幂等，
 *    done/error/手动停止/ invoke 返回 四条路径同时收口时只停一次。
 *  - 通知权限：首次发起生成时请求一次（系统弹窗，无自定义前置说明层），被拒后
 *    不再自动弹（marker 存 localStorage——AppConfig 走 Rust serde 类型化结构，
 *    加字段需要改 Rust，本故事约定 Rust 零改动）。
 *  - 服务 → 前端事件：`__pixieOnGenerationStopped`（预算到点/看门狗/划掉任务归位）
 *    与 `__pixieOnNotificationStop`（通知上的「停止」），由 Kotlin 经
 *    evaluateJavascript 调用，useChat 挂载实现。
 *
 * 本模块保持零 DOM/零 i18n 依赖（window 判空），纯记账逻辑可被 node --test 直测。
 */

export interface PixieGenerationBridge {
  startGenerationTracking(payload: string): void;
  stopGenerationTracking(): void;
  requestNotificationPermission(): void;
  isNotificationPermissionGranted(): boolean;
  openNotificationSettings(): void;
}

type WindowWithBridge = { PixieAndroid?: Partial<PixieGenerationBridge> };

/** Android 原生桥（PixieAndroid）；缺方法或非 Android 环境返回 null。 */
export function androidGenerationBridge(): PixieGenerationBridge | null {
  if (typeof window === "undefined") return null;
  const b = (window as unknown as WindowWithBridge).PixieAndroid;
  if (!b) return null;
  if (
    typeof b.startGenerationTracking !== "function" ||
    typeof b.stopGenerationTracking !== "function"
  ) {
    return null;
  }
  return b as PixieGenerationBridge;
}

// ---- 通知权限 ----

const NOTIF_PERM_REQUESTED_KEY = "pixie-notif-perm-requested";

export function hasRequestedNotificationPermission(): boolean {
  try {
    return window.localStorage.getItem(NOTIF_PERM_REQUESTED_KEY) === "1";
  } catch {
    return true; // 存储不可用时按「已请求过」处理：宁可少弹，不可反复打扰
  }
}

export function markNotificationPermissionRequested(): void {
  try {
    window.localStorage.setItem(NOTIF_PERM_REQUESTED_KEY, "1");
  } catch {
    // ignore
  }
}

export function isNotificationPermissionGranted(): boolean {
  const b = androidGenerationBridge();
  if (!b || typeof b.isNotificationPermissionGranted !== "function") return false;
  try {
    return b.isNotificationPermissionGranted();
  } catch {
    return false;
  }
}

export function openNotificationSettings(): void {
  try {
    androidGenerationBridge()?.openNotificationSettings();
  } catch {
    // ignore
  }
}

/** 生成回合发起时的通知权限动作：只在首次请求一次；Android 13 以下由 native 侧空操作。 */
export function requestNotificationPermissionOnce(): void {
  const b = androidGenerationBridge();
  if (!b || typeof b.requestNotificationPermission !== "function") return;
  if (hasRequestedNotificationPermission()) return;
  markNotificationPermissionRequested();
  try {
    b.requestNotificationPermission();
  } catch {
    // ignore
  }
}

// ---- 生成回合记账 ----

export class GenerationTracker {
  private generating = new Set<string>();
  private readonly bridge: PixieGenerationBridge | null;

  constructor(bridge: PixieGenerationBridge | null) {
    this.bridge = bridge;
  }

  /** 当前仍在生成的会话 id（快照）。 */
  get ids(): string[] {
    return [...this.generating];
  }

  isGenerating(conversationId: string): boolean {
    return this.generating.has(conversationId);
  }

  /** 一路生成开始（sendMessage 发起时）。同一会话重复 begin 幂等。 */
  begin(conversationId: string, payload: string): void {
    if (!this.bridge || this.generating.has(conversationId)) return;
    this.generating.add(conversationId);
    try {
      this.bridge.startGenerationTracking(payload);
    } catch {
      // 保活失败不阻断生成本身：大不了退回现状（后台可能被冻结）
    }
  }

  /** 一路生成结束（done/error/手动停止/invoke 返回）。幂等；最后一路结束才停服务。 */
  finish(conversationId: string): void {
    if (!this.generating.delete(conversationId)) return;
    if (this.generating.size === 0) {
      try {
        this.bridge?.stopGenerationTracking();
      } catch {
        // 停不掉时由 native 看门狗/预算兜底收摊
      }
    }
  }

  /** native 归位事件（onTimeout/看门狗/划掉任务）：服务已无条件自停，前端只清账本。 */
  finishAll(): void {
    this.generating.clear();
  }
}

/** 模块级单例：桥在页面加载前已注入（MainActivity.onWebViewCreate 先于页面 JS）。 */
export const generationTracker = new GenerationTracker(androidGenerationBridge());

// ---- 通知 payload（文案由调用方按当前语言给） ----

export interface GenerationNotificationCopy {
  channelName: string;
  title: string;
  text: string;
  stopLabel: string;
}

export function encodeNotificationPayload(copy: GenerationNotificationCopy): string {
  return JSON.stringify(copy);
}

/** 归位决策（spec §4.2）：不允许伪装成 done —— 有正文 → "interrupted"，无正文 → "error"。 */
export function interruptedStatusFor(content: string): "interrupted" | "error" {
  return content.trim().length > 0 ? "interrupted" : "error";
}

// ---- 服务 → 前端事件（window 回调，Kotlin evaluateJavascript 调用） ----

declare global {
  interface Window {
    __pixieOnGenerationStopped?: (payload: { reason: "budget" | "timeout" | "task-removed" }) => void;
    __pixieOnNotificationStop?: () => void;
  }
}
