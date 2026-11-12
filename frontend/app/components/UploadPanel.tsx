"use client";

import { useRef, useState } from "react";
import { uploadVideo } from "../lib/api";

type Notice = { msg: string; ok: boolean } | null;

export default function UploadPanel({
  onUploaded,
}: {
  onUploaded: (jobId: string) => void;
}) {
  const [file, setFile] = useState<File | null>(null);
  const [dragOver, setDragOver] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [progress, setProgress] = useState(0);
  const [notice, setNotice] = useState<Notice>(null);
  const inputRef = useRef<HTMLInputElement>(null);

  const pickFile = (f: File | undefined) => {
    if (!f) return;
    if (!f.type.startsWith("video/")) {
      setNotice({ msg: "Only video files are allowed.", ok: false });
      return;
    }
    setFile(f);
    setNotice(null);
    setProgress(0);
  };

  const upload = async () => {
    if (!file || uploading) return;
    setUploading(true);
    setNotice({ msg: "Uploading…", ok: true });
    setProgress(0);

    try {
      const result = await uploadVideo(file, setProgress);
      setNotice({
        msg: `Upload complete — tracking ${result.jobId}`,
        ok: true,
      });
      setFile(null);
      if (inputRef.current) inputRef.current.value = "";
      onUploaded(result.jobId);
    } catch (e) {
      setNotice({
        msg: e instanceof Error ? e.message : "Upload failed.",
        ok: false,
      });
    } finally {
      setUploading(false);
    }
  };

  return (
    <section className="relative mb-4 overflow-hidden rounded-xl border border-line bg-ink-card p-6">
      <div className="pointer-events-none absolute inset-x-0 top-0 h-px bg-gradient-to-r from-transparent via-sand/30 to-transparent" />
      <h2 className="mb-4 text-sm font-semibold">Upload Video</h2>

      <div
        onClick={() => inputRef.current?.click()}
        onDragOver={(e) => {
          e.preventDefault();
          setDragOver(true);
        }}
        onDragLeave={(e) => {
          e.preventDefault();
          setDragOver(false);
        }}
        onDrop={(e) => {
          e.preventDefault();
          setDragOver(false);
          pickFile(e.dataTransfer.files?.[0]);
        }}
        className={`cursor-pointer rounded-lg border-[1.5px] border-dashed px-6 py-10 text-center transition-all ${
          dragOver
            ? "border-sand bg-sand/10"
            : "border-line bg-ink-surface hover:border-sand/40"
        }`}
      >
        <svg
          className={`mx-auto mb-3 h-10 w-10 ${
            dragOver ? "text-sand" : "text-paper-muted"
          }`}
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.5"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" />
          <polyline points="17 8 12 3 7 8" />
          <line x1="12" y1="3" x2="12" y2="15" />
        </svg>
        <p className="truncate text-sm font-medium">
          {file ? file.name : "Drop your video here"}
        </p>
        <p className="mt-1 text-xs text-paper-muted">
          {file
            ? `${(file.size / 1024 / 1024).toFixed(2)} MB — ready to upload`
            : "or click to browse files"}
        </p>
        <input
          ref={inputRef}
          type="file"
          accept="video/*"
          className="hidden"
          onChange={(e) => pickFile(e.target.files?.[0])}
        />
      </div>

      <button
        onClick={upload}
        disabled={!file || uploading}
        className="mt-4 w-full rounded-lg bg-gradient-to-br from-sand to-sand-light py-2.5 text-sm font-semibold text-ink transition-all hover:-translate-y-px hover:shadow-[0_4px_24px_rgba(201,148,74,0.35)] disabled:cursor-not-allowed disabled:bg-ink-hover disabled:text-paper-muted disabled:shadow-none"
      >
        {uploading ? `Uploading ${progress}%…` : "Upload Video"}
      </button>

      {uploading && (
        <div className="mt-3 h-[3px] overflow-hidden rounded bg-ink-hover">
          <div
            className="h-full rounded bg-gradient-to-r from-sand to-sand-light transition-all"
            style={{ width: `${progress}%` }}
          />
        </div>
      )}

      {notice && (
        <p className={`notice ${notice.ok ? "notice-ok" : "notice-err"}`}>
          {notice.msg}
        </p>
      )}
    </section>
  );
}