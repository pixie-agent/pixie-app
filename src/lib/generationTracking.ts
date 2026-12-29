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

/**
 * 缺陷③ 终态守卫：晚到的终态事件（agent-done / agent-error / invoke 返回 /
 * invoke 失败）只允许覆盖仍在途的消息（"sending"/"streaming"）。
 *
 * 已归位的消息不再被改写——看门狗/预算/划掉任务归位与冷启动 settle
 * （recovery.ts，同为 interruptedStatusFor 口径）写下的 "interrupted" 及空正文
 * 结算的 "error"，被后到的 done/error 冲掉就是缺陷③：S3 实测 interrupted 被
 * 断流后到的 agent-error 冲成错误块；真机形态是 zombie turn 正常跑完后被
 * agent-done/invoke 结算冲成 done（违反「不标完成」）。终态互不覆盖：
 * done 不被晚到 error 翻案，error 不被晚到 done 美化。
 *
 * 新 turn 不受影响：新占位消息的 status 是 "sending"/"streaming"，守卫放行，
 * 该 turn 自己的终态事件照常结算。
 *
 * 参数放宽为 string：本模块保持零导入（node --test 直测），调用方传入的是
 * types.ts 的 MessageStatus，字面量联合天然收窄。无 status 的遗留消息视为
 * 在途放行（undefined 不可能是归位态——settle 路径都写显式状态），保持改动
 * 前行为，守卫只收窄显式终态。
 */
export function terminalEventPatchable(status: string | undefined): boolean {
  return status === undefined || status === "streaming" || status === "sending";
}

/**
 * 缺陷③守卫的补充口径（方向B细化，5b80aba 实测驱动）：手动停止的乐观结算
 * 与晚到的权威完成事件存在竞态——stopGeneration 在 stop_generation 返回后
 * 立即把 status 翻成 done（内容只保留已刷新的流式缓冲），而真停（defect2
 * 重构）让 run_turn 在 ~10ms 后带着部分全文返回并触发 agent-done/invoke
 * 结算；此时消息已是 done，terminalEventPatchable 拒绝结算，权威全文
 * （QA 实测 final_text_len=2925）进不了消息 → UI 只剩一个空格、磁盘
 * done+空正文。
 *
 * 规则：interrupted 永不许翻成 done/error（上面的守卫不变，这是缺陷③的
 * 本体）；但 done 且当前内容为空白（trim 后为空——一个空格也算空）的消息，
 * 允许被携带真实内容的权威终态「只回填内容」——状态保持 done，不升级、
 * 不翻案。正文非空的 done 照旧不可触碰（终态互不覆盖）。
 */
export function terminalContentBackfillable(status: string | undefined, content: string): boolean {
  return status === "done" && content.trim().length === 0;
}

/**
 * 归位来源 vs 真断流分类（settle-banner-fix，R1/R3 口径，QA run-log R6b/R6c/A-10a）。
 *
 * 看门狗/预算/划任务归位都会切断引擎流，后端随后必然报
 * 「stream ended before message_stop」→ 晚到 agent-error。这条错误是归位的
 * *必然回声*，不是新的失败：若照常弹「回答中途断了，请重试。」红横幅，就与
 * 消息框「回答中断了/内容已保留，点继续接着写」语义相反，且横幅区的重试
 * 入口会引导用户重发、丢掉已生成内容。
 *
 * 判据与缺陷③的消息状态守卫（terminalEventPatchable）同源：agent-error 到达
 * 时看该会话最后一条消息——
 *  - 已是显式终态（interrupted/error/done，不可结算）：在途流早已被归位/停止
 *    收口 → 这条错误按归位回声处理（不弹失败横幅；消息自身的终态块照旧展示）。
 *  - 仍在途（sending/streaming/无状态遗留）：流活着死了就是真死 → 真失败，
 *    照常弹横幅（R3：不吞真错误）。
 *  - 没有 assistant 消息（异常形状）：无从判定为回声，保守按真失败展示。
 *
 * 纯函数、零依赖（node --test 直测）；调用方从 allConversationsRef 读最后一条
 * 消息的 role/status 传入。
 */
export function lateErrorIsSettleEcho(
  lastRole: string | undefined,
  lastStatus: string | undefined,
): boolean {
  return lastRole === "assistant" && !terminalEventPatchable(lastStatus);
}

// ---- 服务 → 前端事件（window 回调，Kotlin evaluateJavascript 调用） ----

declare global {
  interface Window {
    __pixieOnGenerationStopped?: (payload: { reason: "budget" | "timeout" | "task-removed" }) => void;
    __pixieOnNotificationStop?: () => void;
  }
}
