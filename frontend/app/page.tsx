"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import RecentJobs from "./components/RecentJobs";
import StatusPanel from "./components/StatusPanel";
import UploadPanel from "./components/UploadPanel";
import { TERMINAL, fetchStatus, type JobInfo, type JobStatus, type RecentJob } from "./lib/api";
import { useStoredState } from "./lib/useStoredState";

const POLL_MS = 3000;
const RECENT_LIMIT = 20;

type Theme = "dark" | "light";

// Stable identities for useSyncExternalStore.
const EMPTY_RECENT: RecentJob[] = [];
const detectTheme = (): Theme =>
  document.documentElement.dataset.theme === "light" ? "light" : "dark";

export default function Home() {
  const [jobIdInput, setJobIdInput] = useState("");
  const [job, setJob] = useState<JobInfo | null>(null);
  const [checking, setChecking] = useState(false);
  const [recent, setRecent] = useStoredState<RecentJob[]>(
    "VideoScale-recent",
    EMPTY_RECENT,
    () => EMPTY_RECENT
  );
  const [theme, setTheme] = useStoredState<Theme>(
    "VideoScale-theme",
    "dark",
    detectTheme
  );
  const [notice, setNotice] = useState<{ msg: string; ok: boolean } | null>(null);
  const pollRef = useRef<ReturnType<typeof setInterval> | null>(null);

  const stopPoll = useCallback(() => {
    if (pollRef.current) clearInterval(pollRef.current);
    pollRef.current = null;
  }, []);

  useEffect(() => stopPoll, [stopPoll]);

  const toggleTheme = () => {
    const next: Theme = theme === "dark" ? "light" : "dark";
    setTheme(next);
    document.documentElement.dataset.theme = next;
  };

  const upsertRecent = useCallback((jobId: string, status: JobStatus) => {
    setRecent((prev) =>
      [{ jobId, status }, ...prev.filter((j) => j.jobId !== jobId)].slice(0, RECENT_LIMIT)
    );
  }, []);

  const watchJob = useCallback(
    (id: string) => {
      stopPoll();
      pollRef.current = setInterval(async () => {
        try {
          const data = await fetchStatus(id);
          if (!data) return stopPoll();
          setJob(data);
          upsertRecent(data.jobId, data.status);
          if (TERMINAL.includes(data.status)) stopPoll();
        } catch {
          stopPoll();
        }
      }, POLL_MS);
    },
    [stopPoll, upsertRecent]
  );

  const checkStatus = useCallback(
    async (id?: string) => {
      const target = (id ?? jobIdInput).trim();
      if (!target) {
        setJob(null);
        setNotice({ msg: "Enter a Job ID first.", ok: false });
        return;
      }
      setChecking(true);
      setNotice(null);
      try {
        const data = await fetchStatus(target);
        if (!data) {
          setJob(null);
          stopPoll();
          setNotice({ msg: `No job found: ${target}`, ok: false });
          return;
        }
        setJob(data);
        setJobIdInput(data.jobId);
        upsertRecent(data.jobId, data.status);
        watchJob(data.jobId);
      } catch (e) {
        setNotice({
          msg: e instanceof Error ? e.message : "Lookup failed",
          ok: false,
        });
      } finally {
        setChecking(false);
      }
    },
    [jobIdInput, stopPoll, upsertRecent, watchJob]
  );

  const handleUploaded = useCallback(
    (jobId: string) => {
      upsertRecent(jobId, "PENDING");
      setJobIdInput(jobId);
      void checkStatus(jobId);
    },
    [checkStatus, upsertRecent]
  );

  return (
    <div className="mx-auto w-full max-w-xl px-5 pb-16 pt-14">
      <header className="relative mb-10 text-center">
        <button
          onClick={toggleTheme}
          aria-label={theme === "dark" ? "Switch to light theme" : "Switch to dark theme"}
          title={theme === "dark" ? "Light theme" : "Dark theme"}
          className="absolute right-0 top-0 rounded-md border border-line bg-ink-card p-2 text-paper-muted transition-colors hover:border-sand hover:text-sand"
        >
          {theme === "dark" ? (
            <svg className="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
              <circle cx="12" cy="12" r="4" />
              <line x1="12" y1="2" x2="12" y2="5" />
              <line x1="12" y1="19" x2="12" y2="22" />
              <line x1="2" y1="12" x2="5" y2="12" />
              <line x1="19" y1="12" x2="22" y2="12" />
              <line x1="4.9" y1="4.9" x2="7" y2="7" />
              <line x1="17" y1="17" x2="19.1" y2="19.1" />
              <line x1="4.9" y1="19.1" x2="7" y2="17" />
            </svg>
          ) : (
            <svg className="h-4 w-4" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z" />
            </svg>
          )}
        </button>

        <div className="mx-auto mb-4 flex h-12 w-12 items-center justify-center rounded-xl bg-gradient-to-br from-sand to-sand-light text-xl font-bold text-[#0b0f1a] shadow-[0_8px_32px_rgba(201,148,74,0.25)]">
          V
        </div>
        <h1 className="text-3xl font-bold tracking-tight">VideoScale</h1>
        <p className="mt-2 text-[11px] font-semibold uppercase tracking-[0.2em] text-paper-muted">
          Video Processing Pipeline
        </p>
      </header>

      <UploadPanel onUploaded={handleUploaded} />

      <StatusPanel
        job={job}
        jobIdInput={jobIdInput}
        checking={checking}
        onJobIdChange={setJobIdInput}
        onCheck={() => void checkStatus()}
      />

      {notice && (
        <p className={`notice mb-4 ${notice.ok ? "notice-ok" : "notice-err"}`}>
          {notice.msg}
        </p>
      )}

      <RecentJobs recent={recent} onSelect={(id) => void checkStatus(id)} />

      <footer className="mt-10 border-t border-line pt-5 text-center">
        <p className="text-xs text-paper-muted">
          VideoScale — Spring Boot API + Next.js UI
        </p>
      </footer>
    </div>
  );
}