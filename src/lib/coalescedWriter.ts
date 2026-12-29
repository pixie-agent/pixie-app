/** Coalesced, serialized writer (one in flight; newest wins).
 *
 *  从 storage.ts 抽出的纯逻辑层（零依赖可直测，仓库测试约定）。storage 的
 *  落盘走 invoke；缺陷①（2026-12-29 B3 验收实测）里一次永不结算的 save
 *  invoke 让 drain 循环永远停在 await 上，running 恒为 true，之后所有
 *  markDirty 都被 if (running) 吞掉——整个会话落盘零次。所以每次 save
 *  往返限定在 timeoutMs 内：超时视为本次失败并重新标脏自动重试（重试
 *  以 timeoutMs+delayMs 为周期持续到成功；IPC 真死时日志每周期一条，
 *  持续报障是期望行为）。迟到的完成只是同一份全量快照的重复写，幂等无害。
 */

/** 限定一次 promise 往返的上限；超时按失败结算。败者分支挂上 catch，
 *  避免超时后迟到的 rejection 变成 unhandledrejection。 */
async function withTimeout(p: Promise<void>, ms: number): Promise<void> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    await Promise.race([
      p,
      new Promise<never>((_, reject) => {
        timer = setTimeout(() => reject(new Error(`save timed out after ${ms}ms`)), ms);
      }),
    ]);
  } finally {
    if (timer) clearTimeout(timer);
    p.catch(() => {});
  }
}

export function makeWriter(
  save: () => Promise<void>,
  delayMs: number,
  timeoutMs = 10_000,
): () => void {
  let dirty = false;
  let running = false;
  let timer: ReturnType<typeof setTimeout> | null = null;

  async function flush(): Promise<void> {
    running = true;
    // save() 内部重读实时模块态。异常全部在循环内结算，不会外抛。
    while (dirty) {
      dirty = false;
      try {
        await withTimeout(save(), timeoutMs);
      } catch (e) {
        // 本笔失败（含超时）：到没到磁盘未知，重新标脏——挂死的那笔载荷
        // 在无新写入时也会被重试（缺陷①正是「挂死期间无状态变化」的
        // 场景），然后跳出，由下方重试节拍接手。
        console.error("[storage] save failed", e);
        dirty = true;
        break;
      }
    }
    running = false;
    if (dirty) {
      // 失败重试，或最后一次 await 期间到达的新写——重新排队而不是丢掉。
      timer = setTimeout(() => {
        timer = null;
        void flush();
      }, delayMs);
    }
  }

  return function markDirty(): void {
    dirty = true;
    if (running) return; // the drain loop will pick this up
    if (timer) clearTimeout(timer);
    timer = setTimeout(() => {
      timer = null;
      void flush();
    }, delayMs);
  };
}
