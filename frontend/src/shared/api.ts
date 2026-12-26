import axios from "axios";
import { QueryClient, useQuery } from "@tanstack/react-query";
import type { Account } from "./contracts";
export const client = new QueryClient({
  defaultOptions: {
    queries: { retry: false, gcTime: 0, refetchOnWindowFocus: true },
  },
});
// Keep decimal source text intact across display and schedule edits.
export const decimalJSON = JSON as JSON & {
  rawJSON: (value: string) => unknown;
};
export function parseResponse(text: string) {
  if (!text) return null;
  return JSON.parse(
    text,
    function (
      this: Record<string, unknown>,
      key: string,
      value: unknown,
      context?: { source: string },
    ) {
      if (
        context &&
        typeof value === "number" &&
        (key === "amount" || (key === "total" && "rowCount" in this))
      )
        return decimalJSON.rawJSON(context.source);
      return value;
    },
  );
}
const http = axios.create({
  baseURL: "/api/v1",
  timeout: 15000,
  transformResponse: [
    (data, headers) =>
      typeof data === "string" &&
      String(headers?.["content-type"]).includes("json")
        ? parseResponse(data)
        : data,
  ],
});
let token = "";
let timer: number;
export function clearSession(message = "") {
  token = "";
  clearTimeout(timer);
  client.clear();
  window.dispatchEvent(new CustomEvent("sessionEnd", { detail: message }));
}
export function problem(error: unknown) {
  if (error instanceof RequestError) return error.message;
  if (!axios.isAxiosError(error)) return "Could not complete the request.";
  const data = error.response?.data;
  const messages: Record<number, string> = {
    400: "Check the supplied fields and limits.",
    401: "Check your email and password.",
    403: "Access denied.",
    404: "Resource unavailable.",
    409: "State changed or request conflicts. Refresh and try again.",
    413: "Request too large.",
    429: "Quota reached. Try again later.",
  };
  const code = String(data?.code || "");
  const id = String(data?.correlationId || "");
  return [
    messages[error.response?.status ?? 0] ||
      "Service unavailable. Check your connection and retry.",
    /^[A-Z_0-9]{2,64}$/.test(code) ? code : "",
    /^[a-f0-9-]{36}$/i.test(id) ? "Reference " + id : "",
  ]
    .join(" ")
    .trim();
}
// Cache only the public message and status, never Axios headers or request data.
class RequestError extends Error {
  constructor(
    error: unknown,
    readonly status?: number,
  ) {
    super(problem(error));
  }
}
export async function request<T>(
  url: string,
  method = "GET",
  data?: unknown,
  signal?: AbortSignal,
  key?: string,
) {
  const session = token;
  try {
    const result = await http.request<T>({
      url,
      method,
      data,
      signal,
      headers: {
        ...(session && { Authorization: "Bearer " + session }),
        ...(key && { "Idempotency-Key": key }),
      },
    });
    if (token !== session) throw Error();
    return result.data;
  } catch (e) {
    if (
      session &&
      token === session &&
      axios.isAxiosError(e) &&
      (e.response?.status === 401 || e.response?.status === 403)
    )
      clearSession("Session ended. Please sign in again.");
    throw new RequestError(
      e,
      axios.isAxiosError(e) ? e.response?.status : undefined,
    );
  }
}
export async function login(credentials: { email: string; password: string }) {
  const result = await request<{ accessToken: string; expiresIn: number }>(
    "/auth/login",
    "POST",
    credentials,
  );
  token = result.accessToken;
  timer = window.setTimeout(
    () => clearSession("Session expired. Sign in again."),
    result.expiresIn * 1000,
  );
  try {
    return await request<Account>("/auth/me");
  } catch (e) {
    clearSession();
    throw e;
  }
}
export const interval = Math.min(
  2147483647,
  Math.max(1000, Number(import.meta.env.VITE_POLL_MS) || 5000),
);
export function useRead<T>(
  path: string,
  poll: boolean | ((data: T | undefined) => boolean) = true,
  load?: (signal: AbortSignal) => Promise<T>,
) {
  return useQuery<T>({
    queryKey: [path],
    queryFn: ({ signal }) =>
      load ? load(signal) : request<T>(path, "GET", undefined, signal),
    refetchInterval: (q) =>
      (typeof poll === "function" ? poll(q.state.data) : poll) &&
      q.state.fetchStatus === "idle" &&
      (!q.state.error ||
        !(q.state.error instanceof RequestError) ||
        !q.state.error.status ||
        q.state.error.status >= 500)
        ? interval
        : false,
  });
}
