/**
 * 扫码连接覆盖层：打开后置相机（WebView getUserMedia），jsQR 逐帧解码，识别到内容回调后立即关闭。
 *
 * 平台事实（读 wry 0.55 生成代码得出）：
 *  · Android WebView 的 getUserMedia 走 RustWebChromeClient.onPermissionRequest——它已实现
 *    VIDEO_CAPTURE → CAMERA 运行时权限授权，成功 grant、被拒 deny（页面收到 NotAllowedError）。
 *    所以相机权限申请不需要任何原生新代码，manifest 声明 CAMERA 即可。
 *  · jsQR 是纯 JS 解码器（MIT，~40KB），不依赖谷歌服务；GMS 缺失的手机同样可用
 *    （Chromium 内置 BarcodeDetector 在无 GMS 设备上不可用，故不采用）。
 *
 * 隐私：相机流只在本页 canvas 里解码，不拍照、不存图、不上传；组件卸载/关闭即 stop 所有轨道释放相机。
 */

import { useCallback, useEffect, useRef, useState } from "react";
import jsQR from "jsqr";
import { useTranslation } from "react-i18next";

interface QrScannerProps {
  /** 识别到二维码内容（已在组件内停掉相机流） */
  onResult: (text: string) => void;
  onClose: () => void;
}

type Phase = "starting" | "active" | "denied" | "failed";

/** Android 侧桥（MainActivity.kt 暴露）；桌面/浏览器冒烟测试里由测试桩提供。 */
function openAppSettings(): void {
  const android = (window as unknown as { PixieAndroid?: { openAppSettings?: () => void } }).PixieAndroid;
  try {
    android?.openAppSettings?.();
  } catch {
    /* 桥不可用时按钮退化为无效，不崩 */
  }
}

/** 解码节流与画质参数：降采样省 CPU（长边 ≤ 480px 已足够解码近距离手机拍摄的二维码）。 */
const DECODE_INTERVAL_MS = 140;
const MAX_DECODE_SIDE = 480;

export default function QrScanner({ onResult, onClose }: QrScannerProps) {
  const { t } = useTranslation();
  const [phase, setPhase] = useState<Phase>("starting");
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const timerRef = useRef<number | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  /** 回调引用：解码循环里拿最新值，不重启循环（render 期间不写 ref，交给 effect）。 */
  const onResultRef = useRef(onResult);
  useEffect(() => {
    onResultRef.current = onResult;
  }, [onResult]);
  /** 识别到一帧后立即收手，避免重复回调。 */
  const doneRef = useRef(false);

  const stopCamera = useCallback(() => {
    if (timerRef.current !== null) {
      window.clearInterval(timerRef.current);
      timerRef.current = null;
    }
    streamRef.current?.getTracks().forEach((track) => track.stop());
    streamRef.current = null;
    const video = videoRef.current;
    if (video) video.srcObject = null;
  }, []);

  useEffect(() => {
    let cancelled = false;

    const start = async () => {
      try {
        const stream = await navigator.mediaDevices.getUserMedia({
          video: { facingMode: { ideal: "environment" }, width: { ideal: 1280 }, height: { ideal: 720 } },
          audio: false,
        });
        if (cancelled) {
          stream.getTracks().forEach((track) => track.stop());
          return;
        }
        streamRef.current = stream;
        const video = videoRef.current;
        if (video) {
          video.srcObject = stream;
          try {
            await video.play();
          } catch {
            /* 自动播放被拦时用户点一下画面即可；不影响解码循环 */
          }
        }
        setPhase("active");

        // 解码循环：降采样 → jsQR。识别成功后停相机、停循环、回调。
        timerRef.current = window.setInterval(() => {
          if (doneRef.current) return;
          const v = videoRef.current;
          if (!v || v.readyState < 2 || !v.videoWidth) return;
          const scale = Math.min(1, MAX_DECODE_SIDE / Math.max(v.videoWidth, v.videoHeight));
          const w = Math.max(1, Math.round(v.videoWidth * scale));
          const h = Math.max(1, Math.round(v.videoHeight * scale));
          let canvas = canvasRef.current;
          if (!canvas) {
            canvas = document.createElement("canvas");
            canvasRef.current = canvas;
          }
          if (canvas.width !== w || canvas.height !== h) {
            canvas.width = w;
            canvas.height = h;
          }
          const ctx = canvas.getContext("2d", { willReadFrequently: true });
          if (!ctx) return;
          ctx.drawImage(v, 0, 0, w, h);
          const image = ctx.getImageData(0, 0, w, h);
          const code = jsQR(image.data, w, h, { inversionAttempts: "attemptBoth" });
          if (code?.data) {
            doneRef.current = true;
            stopCamera();
            onResultRef.current(code.data);
          }
        }, DECODE_INTERVAL_MS);
      } catch (err) {
        if (cancelled) return;
        const name = (err as DOMException)?.name ?? "";
        if (name === "NotAllowedError" || name === "SecurityError") {
          // 运行时权限被拒（首次拒绝或系统设置里关了相机）
          setPhase("denied");
        } else {
          // NotFoundError：无相机；OverconstrainedError 等：约束不满足/设备异常
          setPhase("failed");
        }
      }
    };

    void start();
    return () => {
      cancelled = true;
      stopCamera();
    };
  }, [stopCamera]);

  return (
    <div className="fixed inset-0 z-[80] bg-black flex flex-col">
      {/* 顶栏：标题 + 关闭 */}
      <div className="shrink-0 flex items-center justify-between px-5 py-4 text-white/90">
        <h2 className="text-base font-semibold">{t("remote.scanTitle")}</h2>
        <button
          type="button"
          onClick={() => {
            stopCamera();
            onClose();
          }}
          className="p-1.5 rounded-lg hover:bg-white/10 transition-colors"
          aria-label={t("common.close")}
        >
          <svg width="18" height="18" viewBox="0 0 18 18" fill="none">
            <path d="M4 4L14 14M14 4L4 14" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
          </svg>
        </button>
      </div>

      {/* 相机画面 + 取景框 */}
      <div className="relative flex-1 min-h-0">
        <video
          ref={videoRef}
          playsInline
          muted
          autoPlay
          className="absolute inset-0 w-full h-full object-cover"
        />
        {phase === "active" && (
          <>
            {/* 四角取景框（纯 CSS，纯视觉） */}
            <div className="absolute inset-0 flex items-center justify-center pointer-events-none">
              <div className="relative w-64 h-64 max-w-[70vw] max-h-[70vw]">
                {["top-0 left-0 border-t-2 border-l-2 rounded-tl-lg", "top-0 right-0 border-t-2 border-r-2 rounded-tr-lg", "bottom-0 left-0 border-b-2 border-l-2 rounded-bl-lg", "bottom-0 right-0 border-b-2 border-r-2 rounded-br-lg"].map((pos) => (
                  <div key={pos} className={`absolute w-10 h-10 border-white/90 ${pos}`} />
                ))}
              </div>
            </div>
            <div className="absolute bottom-8 left-0 right-0 flex justify-center pointer-events-none">
              <p className="px-4 py-2 rounded-lg bg-black/60 text-white/85 text-xs">{t("remote.scanHint")}</p>
            </div>
          </>
        )}
        {phase === "starting" && (
          <div className="absolute inset-0 flex flex-col items-center justify-center gap-3 text-white/80 text-xs">
            <span className="w-6 h-6 border-2 border-white/30 border-t-white rounded-full animate-spin" />
            <span>{t("remote.scanStarting")}</span>
          </div>
        )}
        {(phase === "denied" || phase === "failed") && (
          <div className="absolute inset-0 flex flex-col items-center justify-center gap-4 px-8 text-center">
            <p className="text-white/85 text-xs leading-relaxed max-w-xs">
              {phase === "denied" ? t("remote.scanDenied") : t("remote.scanFailed")}
            </p>
            {phase === "denied" && (
              <button
                type="button"
                onClick={() => openAppSettings()}
                className="px-4 py-2 rounded-lg bg-[var(--accent)] hover:bg-[var(--accent-hover)] text-white text-xs font-medium transition-colors"
              >
                {t("remote.scanOpenSettings")}
              </button>
            )}
            <button
              type="button"
              onClick={() => {
                stopCamera();
                onClose();
              }}
              className="px-4 py-2 rounded-lg bg-white/10 hover:bg-white/20 text-white/90 text-xs transition-colors"
            >
              {t("common.close")}
            </button>
          </div>
        )}
      </div>

      {/* 底部：返回键同样会关闭这里（RemoteOffice 的返回键钩子先关扫码）。 */}
      <div className="shrink-0 h-12" aria-hidden="true" />
    </div>
  );
}
