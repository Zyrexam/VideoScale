"use client";

import type { RecentJob } from "../lib/api";
import StatusBadge from "./StatusBadge";

export default function RecentJobs({
  recent,
  onSelect,
}: {
  recent: RecentJob[];
  onSelect: (jobId: string) => void;
}) {
  return (
    <section className="relative overflow-hidden rounded-xl border border-line bg-ink-card p-6">
      <div className="pointer-events-none absolute inset-x-0 top-0 h-px bg-gradient-to-r from-transparent via-sand/30 to-transparent" />
      <h2 className="mb-2 text-sm font-semibold">Recent Jobs</h2>

      {recent.length === 0 ? (
        <p className="py-2 text-center text-[13px] text-paper-muted">No jobs yet</p>
      ) : (
        <ul>
          {recent.map((j) => (
            <li key={j.jobId}>
              <button
                onClick={() => onSelect(j.jobId)}
                className="flex w-full items-center justify-between gap-3 rounded-md px-2 py-2.5 text-left transition-colors hover:bg-ink-hover"
              >
                <span className="min-w-0 truncate font-mono text-xs text-paper-dim">
                  {j.jobId}
                </span>
                <StatusBadge status={j.status} />
              </button>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}