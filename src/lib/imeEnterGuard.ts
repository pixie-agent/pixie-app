/**
 * 中文 IME「组字回车不误发送」的共享守卫（5 处回车提交入口共用，时间由调用方注入以便单测）。
 *
 * 背景：用中文输入法打字时，回车的语义是「确认候选词/上屏」，不是「发送」。浏览器给页面
 * 的组字信号有两个，但都有漏网：
 *   1. KeyboardEvent.isComposing —— 组字进行中的 keydown 才为 true；
 *   2. keyCode === 229 —— WebView/浏览器把组字中的按键统一标记为「IME 处理中」。
 * Gboard 中文、三星键盘等 Android 输入法的部分流程里，compositionend（组字结束）
 * 先于「确认回车」的 keydown 到达，这条 keydown 的 isComposing 已是 false、keyCode
 * 已是 13，两个现有信号都兜不住，于是「确认上屏的回车」被当成「发送」。
 *
 * 兜底办法（主流编辑器同款思路）：compositionend 时记录时间戳，紧随其后极短窗口内
 * 到达的 Enter 仍然视为「确认组字的回车」，一律不触发提交。
 *
 * 窗口取 150ms 的理由（IMeEnterGuard）：
 *   - 「确认回车」和 compositionend 属于同一次 IME 提交的事件串，在 Android WebView
 *     里按帧分批派发，两者间隔通常 <10ms，卡顿设备跨 2-3 个 vsync 也 <100ms——150ms
 *     覆盖得住最坏情况；
 *   - 用户「组完字立刻再按回车发送」需要松键再重新按下同一个键并切换意图，软键盘上
 *     最快的节奏也在 ~200ms 量级，硬件键盘连续两次有意回车同样 >150ms——150ms 基本
 *     不误伤；就算偶尔撞上，代价只是「再按一次回车」，不是误发数据；
 *   - 300ms 量级则开始吃掉真实存在的「组完字马上发送」节奏（200-300ms 很常见），
 *     所以取能覆盖事件串最坏间隔的下限附近，而不是往大取。
 * 窗口内的回车同时 preventDefault：textarea 的默认行为是插换行，确认回车不属于
 * 页面，不该留下副作用。窗口之外回车行为与原来完全一致。
 */

/** compositionend 之后多少毫秒内到达的 Enter 仍视为「确认组字的回车」（毫秒）。 */
export const IME_COMPOSITION_END_GRACE_MS = 150;

/** 各输入框自己的「最近一次 compositionend 时刻」，按元素隔离（模型自定义输入和主聊天框同屏也不串）。 */
const lastCompositionEndAt = new WeakMap<object, number>();

/** 组字结束时由 onCompositionEnd 记录；now 取 performance.now()（测试注入固定值）。 */
export function noteCompositionEnd(el: object, now: number): void {
  lastCompositionEndAt.set(el, now);
}

export interface ImeKeyEventLike {
  /** KeyboardEvent.isComposing：true = 事件属于仍在进行的组字。 */
  isComposing?: boolean | undefined;
  /** keyCode（已废弃但仍是组字按键的普遍信号）：229 = 「IME 处理中」。 */
  keyCode?: number | undefined;
}

/**
 * 这条 Enter keydown 是否属于 IME 组字（含刚结束的确认回车）。命中即视为
 * 「确认候选词/上屏」的回车，调用方应跳过提交动作。其余情况（无组字痕迹、
 * 窗口已过）返回 false，行为与原实现一致。
 */
export function isImeEnter(
  el: object | null | undefined,
  ev: ImeKeyEventLike,
  now: number,
): boolean {
  if (ev.isComposing) return true;
  if (ev.keyCode === 229) return true;
  if (el === null || el === undefined) return false;
  const at = lastCompositionEndAt.get(el);
  return at !== undefined && now - at < IME_COMPOSITION_END_GRACE_MS;
}
