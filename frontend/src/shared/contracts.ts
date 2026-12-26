export const types = [
  "DEMO_TASK",
  "NOTIFICATION",
  "CSV_PROCESSING",
  "REPORT_GENERATION",
] as const;
export const priorities = ["NORMAL", "HIGH", "LOW"];
export const states = [
  "SCHEDULED",
  "QUEUED",
  "RUNNING",
  "RETRY_PENDING",
  "COMPLETED",
  "FAILED",
  "CANCELLED",
];
export interface Account {
  id: string;
  email: string;
  role: "ADMIN" | "USER";
  status: "ACTIVE" | "DISABLED";
  createdAt: string;
}
export interface Page<T> {
  items: T[];
  offset: number;
  limit: number;
  total: number;
}
export interface Template {
  type: (typeof types)[number];
  priority: string;
  timeoutSeconds: number;
  maxAttempts: number;
  payload: unknown;
}
export interface Job extends Pick<Template, "type" | "priority"> {
  id: string;
  userId: string;
  state: string;
  createdAt: string;
  scheduledAt: string | null;
  queuedAt: string | null;
  finishedAt: string | null;
  replayOfJobId: string | null;
  scheduleId: string | null;
  occurrenceAt: string | null;
}
export interface Detail extends Job, Template {
  attemptCount: number;
  retryAt: string | null;
  startedAt: string | null;
  failureCode: string | null;
  failureSummary: string | null;
}
export interface Attempt {
  attemptNumber: number;
  startedAt: string;
  deadlineAt: string;
  finishedAt: string | null;
  outcome: string;
  failureCode: string | null;
  failureSummary: string | null;
}
export interface Schedule extends Template {
  id: string;
  state: string;
  cron: string;
  zone: string;
  nextFireAt: string | null;
  nextCheckAt: string | null;
  createdAt: string;
  updatedAt: string;
}
export interface Decision {
  id: string;
  kind: string;
  reason: string;
  occurrenceAt: string;
  rangeEnd: string | null;
  createdAt: string;
}
export interface Worker {
  id: string;
  instanceName: string;
  createdAt: string;
  lastHeartbeatAt: string;
  health: string;
  concurrency: number | null;
  activeSlots: number;
  drainingAt: string | null;
}
export interface Stats {
  overview: { state: string; count: number }[];
  timeseries: { bucket: string; count: number }[];
  types?: { type: string; count: number }[];
}
