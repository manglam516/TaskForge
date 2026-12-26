import { Link, useParams } from "react-router-dom";
import { useRead } from "../shared/api";
import type { Page, Schedule, Decision } from "../shared/contracts";
import { types } from "../shared/contracts";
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
import { Jobs } from "./Jobs";
import { Submit } from "./Submit";
export function Schedules() {
  const f = useFilters(),
    query = useRead<Page<Schedule>>("/schedules" + f.search(["state", "type"]));
  return (
    <section className="panel">
      <div className="filters">
        {f.select("state", ["ENABLED", "PAUSED"])}
        {f.select("type", types)}
      </div>
      <Read query={query}>
        {(p) => (
          <>
            {p.items.length ? (
              <Table
                headers={[
                  "Schedule",
                  "Handler",
                  "State",
                  "Cron",
                  "Zone",
                  "Next fire",
                ]}
              >
                {p.items.map((s) => (
                  <tr key={s.id}>
                    <td>
                      <Link to={"/schedules/" + s.id}>#{s.id}</Link>
                    </td>
                    <td>{human(s.type)}</td>
                    <td>
                      <Badge value={s.state} />
                    </td>
                    <td>{s.cron}</td>
                    <td>{s.zone}</td>
                    <td>{time(s.nextFireAt)}</td>
                  </tr>
                ))}
              </Table>
            ) : (
              <Empty />
            )}
            {f.pager(p)}
          </>
        )}
      </Read>
    </section>
  );
}
export function ScheduleDetail({ edit = false }) {
  const { id } = useParams(),
    path = "/schedules/" + id,
    query = useRead<Schedule>(path, !edit);
  return (
    <Read query={query}>
      {(s) =>
        edit ? (
          <Submit schedule={s} key={id} />
        ) : (
          <div className="stack">
            <section className="panel">
              <div className="row">
                <h2>
                  {human(s.type)} #{s.id}
                </h2>
                <Badge value={s.state} />
                <Link to={path + "/edit"}>Edit template</Link>
                {s.state === "ENABLED" ? (
                  <Action
                    key={s.state}
                    label="Pause"
                    path={path + "/pause"}
                    description="Pause future occurrences. Existing jobs will continue."
                  />
                ) : (
                  <Action
                    key={s.state}
                    label="Resume"
                    path={path + "/resume"}
                    description="Resume from the current database time."
                  />
                )}
              </div>
              <Fields
                data={{
                  Cron: s.cron,
                  Zone: s.zone,
                  "Next fire": time(s.nextFireAt),
                  "Next check": time(s.nextCheckAt),
                  Created: time(s.createdAt),
                  Updated: time(s.updatedAt),
                  Priority: s.priority,
                  Timeout: s.timeoutSeconds + " s",
                  Attempts: s.maxAttempts,
                }}
              />
            </section>
            <Jobs schedule={s.id} />
            <Events path={path} />
          </div>
        )
      }
    </Read>
  );
}
function Events({ path }: { path: string }) {
  const f = useFilters("event"),
    query = useRead<Page<Decision>>(path + "/events" + f.search([]));
  return (
    <section className="panel">
      <h2>Scheduling decisions</h2>
      <Read query={query}>
        {(p) => (
          <>
            {p.items.length ? (
              <Table
                headers={[
                  "Kind",
                  "Reason",
                  "Occurrence",
                  "Range end",
                  "Recorded",
                ]}
              >
                {p.items.map((e) => (
                  <tr key={e.id}>
                    <td>{human(e.kind)}</td>
                    <td>{human(e.reason)}</td>
                    <td>{time(e.occurrenceAt)}</td>
                    <td>{time(e.rangeEnd)}</td>
                    <td>{time(e.createdAt)}</td>
                  </tr>
                ))}
              </Table>
            ) : (
              <Empty />
            )}
            {f.pager(p)}
          </>
        )}
      </Read>
    </section>
  );
}
