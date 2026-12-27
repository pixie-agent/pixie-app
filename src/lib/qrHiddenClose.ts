/**
 * 扫码层「页面 hidden 后延迟关闭」的纯状态机（可单测，时间由调用方注入）。
 *
 * 背景：系统权限弹窗出现的一瞬间 WebView 也会收到一次 visibilitychange(hidden)——
 * 如果 hidden 就立刻关层，弹窗一闪就会把扫码层吞掉，权限被拒后 catch 分支里的
 * phase="denied"（「去设置」按钮）永远没有机会显示。
 * 所以 hidden 时只停相机，层先留着；hidden 连续持续超过 closeAfterMs（约 3 秒，
 * 用户真的离开了或去了系统设置）才关层；不足 3 秒就恢复可见则就地恢复
 * （由调用方重新取流或显示被拒态）。
 */

/** 扫码层在页面 hidden 连续持续超过该时长后才关闭（毫秒）。 */
export const QR_LAYER_HIDDEN_CLOSE_MS = 3000;

export interface QrHiddenState {
  /** 页面进入 hidden 的时刻（同一轮 hidden 的起点）；null 表示当前可见。 */
  hiddenSince: number | null;
}

export type QrHiddenAction = "none" | "close";

export function qrHiddenInit(): QrHiddenState {
  return { hiddenSince: null };
}

/** 推进一步状态机：ev 是可见性事件或定时器 tick；返回新状态和「是否应关闭扫码层」。 */
export function qrHiddenStep(
  state: QrHiddenState,
  ev: { type: "hidden" | "visible" | "tick"; at: number },
  closeAfterMs: number = QR_LAYER_HIDDEN_CLOSE_MS,
): { state: QrHiddenState; action: QrHiddenAction } {
  switch (ev.type) {
    case "hidden":
      // 已在 hidden 中（重复事件）：保持原起点，不重启计时。
      if (state.hiddenSince !== null) return { state, action: "none" };
      return { state: { hiddenSince: ev.at }, action: "none" };
    case "visible": {
      // 恢复可见：hidden 已连续持续超过阈值 → 用户真的离开了，关层；
      // 不足阈值 → 取消关闭，调用方就地恢复。
      if (state.hiddenSince !== null && ev.at - state.hiddenSince >= closeAfterMs) {
        return { state: qrHiddenInit(), action: "close" };
      }
      return { state: qrHiddenInit(), action: "none" };
    }
    case "tick":
      // 定时器兜底（Android WebView 退后台会暂停 JS 定时器，tick 可能回到前台才响：
      // visible 事件自己也按已 hidden 时长判定，不依赖 tick 真的能在后台跑）。
      if (state.hiddenSince === null) return { state, action: "none" };
      return { state, action: ev.at - state.hiddenSince >= closeAfterMs ? "close" : "none" };
  }
}
