/**
 * 扫码层「页面 hidden 后延迟关闭」的纯状态机（可单测，时间由调用方注入）。
 *
 * 背景：系统权限弹窗出现的一瞬间 WebView 也会收到一次 visibilitychange(hidden)——
 * 如果 hidden 就立刻关层，弹窗一闪就会把扫码层吞掉，权限被拒后 catch 分支里的
 * phase="denied"（「去设置」按钮）永远没有机会显示。
 * 所以 hidden 时只停相机，层先留着；hidden 连续持续超过 closeAfterMs（约 3 秒，
 * 用户真的离开了或去了系统设置）才关层；不足 3 秒就恢复可见则就地恢复
 * （由调用方重新取流或显示被拒态）。
 *
 * 权限请求窗口（permStart/permEnd）：从调用 getUserMedia 起到它成功或失败为止，
 * 这期间的 hidden 全部是系统权限弹窗造成的，不是用户离开——首次安装的用户读弹窗
 * 往往超过 3 秒，不允许这段时间把层关掉。所以请求进行中 hidden 不计时、tick/visible
 * 都不产生 close；permEnd 时把 hidden 计时清零重新起算（若 permEnd 时页面仍处于
 * hidden，由调用方补发一个 hidden 事件，让计时从请求结束那一刻重新开始）。
 * 请求结束后行为与原来完全一致：hidden 超过阈值才关层。
 */

/** 扫码层在页面 hidden 连续持续超过该时长后才关闭（毫秒）。 */
export const QR_LAYER_HIDDEN_CLOSE_MS = 3000;

export interface QrHiddenState {
  /** 页面进入 hidden 的时刻（同一轮 hidden 的起点）；null 表示当前可见或计时被权限窗口重置。 */
  hiddenSince: number | null;
  /** 相机权限请求是否还在等结果（getUserMedia 已调用、未成功未失败）。 */
  permPending: boolean;
}

export type QrHiddenAction = "none" | "close";

/** hidden/visible/tick 之外，权限请求窗口的两个事件：permStart=发起请求，permEnd=请求出了结果。 */
export type QrHiddenEvent =
  | { type: "hidden" | "visible" | "tick"; at: number }
  | { type: "permStart" | "permEnd"; at: number };

export function qrHiddenInit(): QrHiddenState {
  return { hiddenSince: null, permPending: false };
}

/** 推进一步状态机：ev 是可见性事件、定时器 tick 或权限请求窗口事件；返回新状态和「是否应关闭扫码层」。 */
export function qrHiddenStep(
  state: QrHiddenState,
  ev: QrHiddenEvent,
  closeAfterMs: number = QR_LAYER_HIDDEN_CLOSE_MS,
): { state: QrHiddenState; action: QrHiddenAction } {
  switch (ev.type) {
    case "permStart":
      // 发起权限请求：进入请求窗口。重复 permStart 幂等；同时把 hidden 计时清零——
      // 从现在起到请求出结果之间的 hidden 都是弹窗造成的，不许带入关层判定。
      if (state.permPending) return { state, action: "none" };
      return { state: { hiddenSince: null, permPending: true }, action: "none" };
    case "permEnd":
      // 请求出了结果：离开请求窗口，hidden 计时清零重新起算。页面此刻若仍 hidden，
      // 调用方应紧跟补发一个 hidden 事件（计时从请求结束那一刻重新开始）。
      if (!state.permPending) return { state, action: "none" };
      return { state: { hiddenSince: null, permPending: false }, action: "none" };
    case "hidden":
      // 请求进行中的 hidden 是弹窗造成的：不计时。其余照旧（已在 hidden 中保持原起点）。
      if (state.permPending) return { state, action: "none" };
      if (state.hiddenSince !== null) return { state, action: "none" };
      return { state: { ...state, hiddenSince: ev.at }, action: "none" };
    case "visible": {
      // 请求进行中的 visible：不产生 close，窗口继续，等 permEnd。
      if (state.permPending) return { state, action: "none" };
      // 恢复可见：hidden 已连续持续超过阈值 → 用户真的离开了，关层；
      // 不足阈值 → 取消关闭，调用方就地恢复。
      if (state.hiddenSince !== null && ev.at - state.hiddenSince >= closeAfterMs) {
        return { state: qrHiddenInit(), action: "close" };
      }
      return { state: qrHiddenInit(), action: "none" };
    }
    case "tick":
      // 请求进行中：定时器兜底也不许关层。其余照旧（Android WebView 退后台会暂停 JS
      // 定时器，tick 可能回到前台才响：visible 事件自己也按已 hidden 时长判定，
      // 不依赖 tick 真的能在后台跑）。
      if (state.permPending) return { state, action: "none" };
      if (state.hiddenSince === null) return { state, action: "none" };
      return { state, action: ev.at - state.hiddenSince >= closeAfterMs ? "close" : "none" };
  }
}
