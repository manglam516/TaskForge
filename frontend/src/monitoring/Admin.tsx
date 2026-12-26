import { useRead } from "../shared/api";
import type { Account, Page, Worker } from "../shared/contracts";
import {
  Action,
  Badge,
  Empty,
  Read,
  Table,
  time,
  useFilters,
} from "../shared/ui";
export function Accounts({ me }: { me: Account }) {
  const f = useFilters(),
    query = useRead<Page<Account>>("/admin/users" + f.search(["status"]));
  return (
    <section className="panel">
      <div className="filters">
        {f.select("status", ["ACTIVE", "DISABLED"])}
      </div>
      <Read query={query}>
        {(p) => (
          <>
            {p.items.length ? (
              <Table
                headers={["ID", "Email", "Role", "Status", "Created", "Action"]}
              >
                {p.items.map((a) => {
                  const active = a.status === "ACTIVE";
                  return (
                    <tr key={a.id}>
                      <td>#{a.id}</td>
                      <td>{a.email}</td>
                      <td>{a.role}</td>
                      <td>
                        <Badge value={a.status} />
                      </td>
                      <td>{time(a.createdAt)}</td>
                      <td>
                        {me.id === a.id ? (
                          "Current account"
                        ) : (
                          <Action
                            key={a.status}
                            path={"/admin/users/" + a.id + "/status"}
                            label={active ? "Disable" : "Enable"}
                            description={
                              "Change access for " +
                              a.email +
                              "? Existing jobs are unaffected."
                            }
                            body={{ status: active ? "DISABLED" : "ACTIVE" }}
                          />
                        )}
                      </td>
                    </tr>
                  );
                })}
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
export function Workers() {
  const f = useFilters(),
    query = useRead<Page<Worker>>("/admin/workers" + f.search(["health"]));
  return (
    <section className="panel">
      <div className="filters">
        {f.select("health", ["ACTIVE", "DRAINING", "STALE", "STOPPED"])}
      </div>
      <Read query={query}>
        {(p) => (
          <>
            {p.items.length ? (
              <Table
                headers={[
                  "Worker",
                  "Health",
                  "Slots in use",
                  "Last heartbeat",
                  "Registered",
                  "Draining since",
                ]}
              >
                {p.items.map((w) => (
                  <tr key={w.id}>
                    <td>
                      {w.instanceName}
                      <small className="block">{w.id}</small>
                    </td>
                    <td>
                      <Badge value={w.health} />
                    </td>
                    <td>
                      {w.activeSlots} / {w.concurrency ?? "—"}
                    </td>
                    <td>{time(w.lastHeartbeatAt)}</td>
                    <td>{time(w.createdAt)}</td>
                    <td>{time(w.drainingAt)}</td>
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
