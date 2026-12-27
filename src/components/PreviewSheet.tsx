import { useEffect, useState } from "react";
import { convertFileSrc, invoke } from "@tauri-apps/api/core";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import { useTranslation } from "react-i18next";
import type { PreviewTarget } from "../types";
import { basename, getExtension, IMAGE_EXTENSIONS } from "../preview";

interface PreviewSheetProps {
  target: PreviewTarget;
  onClose: () => void;
}

/** Bottom sheet that renders a single file (image / markdown / code / text). */
export default function PreviewSheet({ target, onClose }: PreviewSheetProps) {
  const { t } = useTranslation();
  const [text, setText] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);

  const isFile = target.kind === "file";
  const path = isFile ? target.path : "";
  const name = isFile ? basename(target.path) : "";
  const ext = isFile ? getExtension(name) : "";
  const isImage = isFile && IMAGE_EXTENSIONS.has(ext);

  useEffect(() => {
    if (!isFile || isImage) return;
    let cancelled = false;
    invoke<string>("read_file_content", { path })
      .then((content) => {
        if (!cancelled) setText(content);
      })
      .catch(() => {
        if (!cancelled) setFailed(true);
      });
    return () => {
      cancelled = true;
    };
  }, [isFile, isImage, path]);

  const title =
    isFile && name ? name : t("preview.title");

  return (
    <>
      <div className="backdrop" onClick={onClose} />
      <div className="sheet" role="dialog" aria-label={t("preview.title")}>
        <div className="sheet-grip" />
        <div className="sheet-head">
          <span
            className="sheet-title line-clamp-1"
            style={{ maxWidth: "70vw" }}
            title={title}
          >
            {title}
          </span>
          <button
            className="sheet-close"
            onClick={onClose}
            aria-label={t("common.close")}
          >
            ✕
          </button>
        </div>
        <div className="preview-body">
          {!isFile && <div className="preview-empty">{t("preview.failed")}</div>}
          {isFile && !isImage && text === null && !failed && (
            <div className="preview-empty">{t("common.loading")}</div>
          )}
          {isFile && failed && (
            <div className="preview-empty">{t("preview.failed")}</div>
          )}
          {isFile && isImage && <img src={convertFileSrc(path)} alt={name} />}
          {isFile && !isImage && text !== null && (
            <>
              {ext === "md" || ext === "markdown" ? (
                <div className="markdown-body">
                  <ReactMarkdown remarkPlugins={[remarkGfm]}>{text}</ReactMarkdown>
                </div>
              ) : ext === "html" || ext === "htm" ? (
                <iframe
                  title={name}
                  sandbox=""
                  srcDoc={text}
                  style={{
                    width: "100%",
                    height: "60vh",
                    border: "1px solid var(--border)",
                    borderRadius: 12,
                    background: "#fff",
                  }}
                />
              ) : (
                <pre className="code">{text}</pre>
              )}
            </>
          )}
        </div>
      </div>
    </>
  );
}
