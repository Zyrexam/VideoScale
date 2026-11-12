import type { JobStatus } from "../lib/api";

const CLASS_BY_STATUS: Record<JobStatus, string> = {
  COMPLETED: "badge badge-completed",
  FAILED: "badge badge-failed",
  PROCESSING: "badge badge-processing",
  PENDING: "badge badge-pending",
};

export default function StatusBadge({ status }: { status: JobStatus }) {
  return <span className={CLASS_BY_STATUS[status] ?? CLASS_BY_STATUS.PENDING}>{status}</span>;
}