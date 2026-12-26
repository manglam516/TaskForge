import { useRef, useState, type ReactNode } from "react";
import { useSearchParams } from "react-router-dom";
import { Inbox, ChevronRight, ChevronLeft } from "lucide-react";
import type { UseQueryResult } from "@tanstack/react-query";
import { client, problem, request } from "./api";
import type { Page } from "./contracts";
export const human = (s: string) =>
  s
    .replaceAll("_", " ")
    .toLowerCase()
    .replace(/^./, (c) => c.toUpperCase())
    .replace("Csv", "CSV");
export const time = (s?: string | null) =>
  s
    ? new Date(s).toLocaleString("en-GB", {
        dateStyle: "medium",
        timeStyle: "medium",
      })
    : "—";
export function Badge({ value }: { value: string }) {
  return <span className={"badge " + value}>{human(value)}</span>;
}
export function Select({
  label,
  values,
  ...props
}: {
  label: string;
  values: readonly string[];
} & React.SelectHTMLAttributes<HTMLSelectElement>) {
  return (
    <label>
      {label}
      <select {...props}>
        {values.map((v) => (
          <option key={v} value={v}>
            {human(v) || "All"}
          </option>
        ))}
      </select>
    </label>
  );
}
export function Empty() {
  return (
    <div className="empty">
      <Inbox /> No records to show
    </div>
  );
}
export function Read<T>({
  query,
  children,
}: {
  query: UseQueryResult<T>;
  children: (data: T) => ReactNode;
}) {
  return (
    <>
      {query.error && (
        <div role="alert">
          {query.data ? "Showing last update. " : ""}
          {problem(query.error)}{" "}
          <button disabled={query.isFetching} onClick={() => query.refetch()}>
            Retry
          </button>
        </div>
      )}
      {query.data ? (
        children(query.data)
      ) : query.isPending ? (
        <div aria-label="Loading" role="status" className="skeleton" />
      ) : null}
    </>
  );
}
export function Fields({ data }: { data: Record<string, ReactNode> }) {
  return (
    <dl>
      {Object.entries(data).map(([k, v]) => (
        <div key={k}>
          <dt>{k}</dt>
          <dd>{v ?? "—"}</dd>
        </div>
      ))}
    </dl>
  );
}
export function useFilters(prefix = "") {
  const [params, set] = useSearchParams();
  const update = (k: string, v: string) => {
    const p = new URLSearchParams(params);
    p.delete(prefix + "offset");
    if (v) p.set(prefix + k, v);
    else p.delete(prefix + k);
    set(p, { replace: true });
  };
  const select = (key: string, values: readonly string[]) => (
    <Select
      label={human(key)}
      values={["", ...values]}
      value={params.get(prefix + key) || ""}
      onChange={(e) => update(key, e.target.value)}
    />
  );
  const offset = Math.max(0, Number(params.get(prefix + "offset")) || 0);
  function search(keys: string[], limit = 15) {
    const p = new URLSearchParams({
      offset: String(offset),
      limit: String(limit),
    });
    for (const key of keys) {
      const value = params.get(prefix + key);
      if (value) p.set(key, value);
    }
    return "?" + p;
  }
  return {
    select,
    search,
    params,
    update,
    pager: ({ offset, limit, total }: Omit<Page<unknown>, "items">) => (
      <footer>
        <span>
          {total ? Math.min(offset + 1, total) : 0}–
          {Math.min(offset + limit, total)} of {total}
        </span>
        <button
          aria-label="Previous page"
          disabled={!offset}
          onClick={() => update("offset", String(Math.max(0, offset - limit)))}
        >
          <ChevronLeft />
        </button>
        <button
          aria-label="Next page"
          disabled={offset + limit >= total}
          onClick={() => update("offset", String(offset + limit))}
        >
          <ChevronRight />
        </button>
      </footer>
    ),
  };
}
export function Table({
  headers,
  children,
}: {
  headers: string[];
  children: ReactNode;
}) {
  return (
    <div className="scroll" tabIndex={0}>
      <table>
        <thead>
          <tr>
            {headers.map((h) => (
              <th key={h}>{h}</th>
            ))}
          </tr>
        </thead>
        <tbody>{children}</tbody>
      </table>
    </div>
  );
}
export function notify(message: string) {
  window.dispatchEvent(new CustomEvent("notice", { detail: message }));
}
export function Action({
  label,
  path,
  body,
  done,
  description,
}: {
  label: string;
  path: string;
  body?: unknown;
  done?: (id: string) => void;
  description: string;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [busy, set] = useState(false),
    [error, setError] = useState("");
  async function confirm() {
    set(true);
    try {
      const result = await request<{ id: string }>(
        path,
        body ? "PATCH" : "POST",
        body,
      );
      dialog.current?.close();
      if (!dialog.current) return;
      notify(label + " successful");
      void client.invalidateQueries();
      done?.(result.id);
    } catch (e) {
      setError(problem(e));
    } finally {
      set(false);
    }
  }
  return (
    <>
      <button
        disabled={busy}
        onClick={() => {
          setError("");
          dialog.current?.showModal();
        }}
      >
        {label}
      </button>
      <dialog ref={dialog} aria-label={label}>
        <h2>{label}?</h2>
        <p>{description}</p>
        {error && <div role="alert">{error}</div>}
        <div className="row">
          <button onClick={() => dialog.current?.close()}>Go back</button>
          <button className="primary" disabled={busy} onClick={confirm}>
            Confirm
          </button>
        </div>
      </dialog>
    </>
  );
}
