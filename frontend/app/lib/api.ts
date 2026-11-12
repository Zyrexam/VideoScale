export type JobStatus = "PENDING" | "PROCESSING" | "COMPLETED" | "FAILED";

export type JobInfo = {
  jobId: string;
  status: JobStatus;
  createdAt?: string;
  updatedAt?: string;
  errorMessage?: string;
};

export type UploadResult = {
  jobId: string;
  message: string;
  status: string;
};

export type RecentJob = { jobId: string; status: JobStatus };

export const TERMINAL: JobStatus[] = ["COMPLETED", "FAILED"];

export const RENDITIONS = ["720p", "360p"] as const;
export type Rendition = (typeof RENDITIONS)[number];

// Direct backend URL bypasses the Next.js dev proxy (10MB body cap).
const API_BASE = process.env.NEXT_PUBLIC_API_URL ?? "";

export function statusUrl(jobId: string): string {
  return `${API_BASE}/api/videos/status/${jobId}`;
}

/** Redirects to a short-lived MinIO presigned URL, so bytes never cross the API. */
export function downloadUrl(jobId: string, resolution: Rendition): string {
  return `${API_BASE}/api/videos/${jobId}/download/${resolution}`;
}

/** Returns null on 404 so callers can distinguish "no such job" from a real error. */
export async function fetchStatus(id: string): Promise<JobInfo | null> {
  const res = await fetch(statusUrl(id));
  if (res.status === 404) return null;
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  return res.json();
}

/**
 * XMLHttpRequest rather than fetch: xhr.upload.onprogress is the only way to get a real
 * byte-level upload percentage in a browser, and uploads run to 50MB.
 */
export function uploadVideo(
  file: File,
  onProgress: (percent: number) => void
): Promise<UploadResult> {
  return new Promise((resolve, reject) => {
    const form = new FormData();
    form.append("video", file);

    const xhr = new XMLHttpRequest();
    xhr.open("POST", `${API_BASE}/api/videos/upload`);

    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) {
        onProgress(Math.round((e.loaded / e.total) * 100));
      }
    };

    xhr.onload = () => {
      let body: Partial<UploadResult> = {};
      try {
        body = JSON.parse(xhr.responseText);
      } catch {
        /* non-JSON error body */
      }
      if (xhr.status >= 200 && xhr.status < 300 && body.jobId) {
        onProgress(100);
        resolve(body as UploadResult);
      } else {
        reject(new Error(body.message || `Upload failed (HTTP ${xhr.status})`));
      }
    };

    xhr.onerror = () =>
      reject(new Error("Network error. Is the backend running on :8080?"));

    xhr.send(form);
  });
}