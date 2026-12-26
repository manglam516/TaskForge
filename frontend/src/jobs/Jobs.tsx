import { Link, useNavigate, useParams } from "react-router-dom";
import { useRead } from "../shared/api";
import {
  Action,
  Badge,
  Empty,
  Fields,
  human,
  Read,
  Table,
  time,
  useFilters,
} from "../shared/ui";
import {
  priorities,
  states,
  types,
  type Attempt,
  type Detail,
  type Job,
  type Page,
} from "../shared/contracts";
export function Jobs({
  admin = false,
  dead = false,
  schedule = "",
  recent = false,
}) {
  const f = useFilters();
  const path = schedule
    ? "/schedules/" + schedule + "/jobs"
    : dead
      ? "/admin/dead-letter"
      : admin
        ? "/admin/jobs"
        : "/jobs";
  const keys = recent
    ? []
    : [
        "status",
        "priority",
        "type",
        "from",
        "to",
        ...(admin ? ["userId"] : []),
      ];
  const query = useRead<Page<Job>>(path + f.search(keys, recent ? 5 : 15));
  return (
    <section className="panel">
      {recent ? (
        <div className="row justify-between">
          <h2>Recent jobs</h2>
          <Link to={path}>View all →</Link>
        </div>
      ) : (
        schedule && <h2>Generated jobs</h2>
      )}
      {!recent && (
        <div className="filters">
          {!dead && f.select("status", states)}
          {f.select("type", types)}
          {f.select("priority", priorities)}
          {admin && (
            <label>
              Owner ID
              <input
                inputMode="numeric"
                value={f.params.get("userId") || ""}
                onChange={(e) =>
                  f.update("userId", e.target.value.replace(/\D/g, ""))
                }
              />
            </label>
          )}
          {["from", "to"].map((k) => (
            <label key={k}>
              {human(k)} UTC{k === "to" ? " (exclusive)" : ""}
              <input
                type="date"
                value={f.params.get(k)?.slice(0, 10) || ""}
                onChange={(e) =>
                  f.update(
                    k,
                    e.target.value ? e.target.value + "T00:00:00Z" : "",
                  )
                }
              />
            </label>
          ))}
        </div>
      )}
      <Read query={query}>
        {(page) => (
          <>
            {page.items.length ? (
              <Table
                headers={[
                  "Job",
                  "Handler",
                  "Status",
                  "Priority",
                  ...(admin ? ["Owner"] : []),
                  "Created",
                ]}
              >
                {page.items.map((j) => (
                  <tr key={j.id}>
                    <td>
                      <Link to={(admin ? "/admin" : "") + "/jobs/" + j.id}>
                        #{j.id}
                      </Link>
                    </td>
                    <td>{human(j.type)}</td>
                    <td>
                      <Badge value={j.state} />
                    </td>
                    <td>
                      <span className={j.priority}>{human(j.priority)}</span>
                    </td>
                    {admin && <td>#{j.userId}</td>}
                    <td>{time(j.createdAt)}</td>
                  </tr>
                ))}
              </Table>
            ) : (
              <Empty />
            )}
            {!recent && f.pager(page)}
          </>
        )}
      </Read>
    </section>
  );
}
export function JobDetail({ admin = false }) {
  const { id } = useParams(),
    base = admin ? "/admin/jobs" : "/jobs",
    path = base + "/" + id;
  const query = useRead<Detail>(
    path,
    (j) => !j || !["COMPLETED", "FAILED", "CANCELLED"].includes(j.state),
  );
  const navigate = useNavigate();
  return (
    <Read query={query}>
      {(j) => (
        <div className="stack">
          <section className="panel">
            <div className="row">
              <h2>
                {human(j.type)} #{j.id}
              </h2>
              <Badge value={j.state} />
              {["SCHEDULED", "RETRY_PENDING", "QUEUED"].includes(j.state) && (
                <Action
                  label="Cancel job"
                  path={path + "/cancel"}
                  description={"Stop job #" + j.id + " before execution."}
                />
              )}
              {j.state === "FAILED" && (
                <Action
                  label="Replay job"
                  path={path + "/replay"}
                  description="Create a new immediate job for the original owner with a fresh attempt budget."
                  done={(id) => navigate(base + "/" + id)}
                />
              )}
            </div>
            <Fields
              data={{
                Owner: "#" + j.userId,
                Priority: human(j.priority),
                Attempts: j.attemptCount + " / " + j.maxAttempts,
                Timeout: j.timeoutSeconds + " s",
                Created: time(j.createdAt),
                Scheduled: time(j.scheduledAt),
                Queued: time(j.queuedAt),
                Started: time(j.startedAt),
                Finished: time(j.finishedAt),
                "Retry eligible": time(j.retryAt),
                "Replay of": j.replayOfJobId,
                Schedule: j.scheduleId,
                Occurrence: time(j.occurrenceAt),
              }}
            />
            {j.failureCode && (
              <p role="alert">
                {j.failureCode} {j.failureSummary}
              </p>
            )}
            <details>
              <summary>Input payload</summary>
              <pre>{JSON.stringify(j.payload, null, 2)}</pre>
            </details>
          </section>
          {j.state === "COMPLETED" && <Result path={path} />}
          <Attempts key={j.state} path={path} state={j.state} />
        </div>
      )}
    </Read>
  );
}
function Attempts({ path, state }: { path: string; state: string }) {
  const query = useRead<Page<Attempt>>(
    path + "/attempts",
    !["COMPLETED", "CANCELLED", "FAILED"].includes(state),
  );
  return (
    <section className="panel">
      <h2>Attempt history</h2>
      <Read query={query}>
        {(p) =>
          p.items.length ? (
            <Table
              headers={[
                "Attempt",
                "Outcome",
                "Started",
                "Deadline",
                "Finished",
                "Failure",
              ]}
            >
              {p.items.map((a) => (
                <tr key={a.attemptNumber}>
                  <td>{a.attemptNumber}</td>
                  <td>
                    <Badge value={a.outcome} />
                  </td>
                  <td>{time(a.startedAt)}</td>
                  <td>{time(a.deadlineAt)}</td>
                  <td>{time(a.finishedAt)}</td>
                  <td>
                    {a.failureCode ?? "—"} {a.failureSummary}
                  </td>
                </tr>
              ))}
            </Table>
          ) : (
            <Empty />
          )
        }
      </Read>
    </section>
  );
}
function Result({ path }: { path: string }) {
  const query = useRead<{ result: unknown; committedAt: string }>(
    path + "/result",
    false,
  );
  return (
    <section className="panel">
      <h2>Result</h2>
      <Read query={query}>
        {(r) => (
          <>
            <p>Committed {time(r.committedAt)}</p>
            <pre>{JSON.stringify(r.result, null, 2)}</pre>
          </>
        )}
      </Read>
    </section>
  );
}
