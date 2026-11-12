"use client";

import { RENDITIONS, TERMINAL, downloadUrl, type JobInfo } from "../lib/api";
import StatusBadge from "./StatusBadge";

export default function StatusPanel({
  job,
  jobIdInput,
  checking,
  onJobIdChange,
  onCheck,
}: {
  job: JobInfo | null;
  jobIdInput: string;
  checking: boolean;
  onJobIdChange: (value: string) => void;
  onCheck: () => void;
}) {
  const completed = job?.status === "COMPLETED";

  return (
    <section className="relative mb-4 overflow-hidden rounded-xl border border-line bg-ink-card p-6">
      <div className="pointer-events-none absolute inset-x-0 top-0 h-px bg-gradient-to-r from-transparent via-sand/30 to-transparent" />
      <h2 className="mb-4 text-sm font-semibold">Check Status</h2>

      <div className="flex gap-2">
        <input
          value={jobIdInput}
          onChange={(e) => onJobIdChange(e.target.value)}
          onKeyDown={(e) => e.key === "Enter" && onCheck()}
          placeholder="Enter Job ID"
          spellCheck={false}
          className="min-w-0 flex-1 rounded-md border border-line bg-ink-surface px-3 py-2 font-mono text-xs text-paper placeholder:font-sans focus:border-sand focus:outline-none"
        />
        <button
          onClick={onCheck}
          disabled={checking}
          className="rounded-md border border-sand/20 bg-sand/10 px-4 py-2 text-sm font-semibold text-sand transition-colors hover:bg-sand hover:text-ink disabled:opacity-50"
        >
          {checking ? "…" : "Check"}
        </button>
      </div>

      {job && (
        <div className="mt-4 rounded-md border border-line bg-ink-surface p-4">
          <div className="flex items-center justify-between gap-3">
            <span className="text-[11px] font-semibold uppercase tracking-wider text-paper-muted">
              Job Status
            </span>
            <StatusBadge status={job.status} />
          </div>

          <p className="mt-2 break-all font-mono text-xs text-paper-dim">
            {job.jobId}
          </p>

          {(job.createdAt || job.updatedAt) && (
            <p className="mt-1 text-xs text-paper-muted">
              {[
                job.createdAt &&
                  `Created ${new Date(job.createdAt).toLocaleString()}`,
                job.updatedAt &&
                  `Updated ${new Date(job.updatedAt).toLocaleString()}`,
              ]
                .filter(Boolean)
                .join(" · ")}
            </p>
          )}

          {job.errorMessage && <p className="err-text">{job.errorMessage}</p>}

          {completed && (
            <div className="mt-3 flex flex-wrap gap-2">
              {RENDITIONS.map((r) => (
                <a
                  key={r}
                  href={downloadUrl(job.jobId, r)}
                  className="rounded-md border border-sand/20 bg-sand/10 px-3 py-1.5 text-xs font-semibold text-sand transition-colors hover:bg-sand hover:text-ink"
                >
                  Download {r}
                </a>
              ))}
            </div>
          )}

          {!TERMINAL.includes(job.status) && (
            <p className="mt-2 text-xs text-paper-muted">
              Live — auto-refreshing every 3s…
            </p>
          )}
        </div>
      )}
    </section>
  );
}