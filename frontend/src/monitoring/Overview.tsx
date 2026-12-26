import { useState } from "react";
import {
  BarChart,
  Bar,
  CartesianGrid,
  Legend,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import { Boxes, CheckCircle2, CircleX, RotateCw } from "lucide-react";
import { request, useRead } from "../shared/api";
import type { Stats } from "../shared/contracts";
import { Empty, Read, human, Badge } from "../shared/ui";
import { Jobs } from "../jobs/Jobs";
const day = 86400000;
export function Overview({ admin = false }: { admin?: boolean }) {
  const [days, set] = useState(7);
  const query = useRead<Stats & { asOf: number }>(
    (admin ? "system" : "owner") + days,
    true,
    async (signal) => {
      const now = Date.now();
      const range =
        "?from=" +
        new Date(now - days * day).toISOString() +
        "&to=" +
        new Date(now).toISOString();
      const bucket = "&bucket=" + (days === 1 ? "HOUR" : "DAY");
      function get<T>(url: string) {
        return request<T>(url, "GET", undefined, signal);
      }
      if (admin)
        return {
          ...(await get<Stats>("/admin/analytics" + range + bucket)),
          asOf: now,
        };
      const [overview, timeseries, types] = await Promise.allSettled([
        get<Stats["overview"]>("/analytics/overview" + range),
        get<Stats["timeseries"]>("/analytics/timeseries" + range + bucket),
        get<Stats["types"]>("/analytics/job-types" + range),
      ]);
      if (overview.status === "rejected") throw overview.reason;
      if (timeseries.status === "rejected") throw timeseries.reason;
      if (types.status === "rejected") throw types.reason;
      return {
        asOf: now,
        overview: overview.value,
        timeseries: timeseries.value,
        types: types.value,
      };
    },
  );
  return (
    <div className="stack">
      <div className="row justify-between">
        <span>
          Current status of {admin ? "all" : "your"} jobs created in this period
        </span>
        <select
          aria-label="Period"
          value={days}
          onChange={(e) => set(Number(e.target.value))}
        >
          {[1, 7, 30, 90].map((d) => (
            <option key={d} value={d}>
              Last {d === 1 ? "24 hours" : d + " days"}
            </option>
          ))}
        </select>
      </div>
      <Read query={query}>
        {(stats) => <Charts stats={stats} days={days} now={stats.asOf} />}
      </Read>
      <Jobs admin={admin} recent />
    </div>
  );
}
export function Charts({
  stats,
  days,
  now,
}: {
  stats: Stats;
  days: number;
  now: number;
}) {
  const total = stats.overview.reduce((a, x) => a + x.count, 0);
  const count = (state: string) =>
    stats.overview.find((x) => x.state === state)?.count ?? 0;
  const step = days === 1 ? day / 24 : day;
  const buckets = new Map(
    stats.timeseries.map((t) => [Date.parse(t.bucket), t.count]),
  );
  const series = Array.from({ length: days === 1 ? 25 : days + 1 }, (_, i) => {
    const t = Math.floor((now - days * day) / step) * step + i * step;
    return {
      label:
        new Date(t)
          .toISOString()
          .slice(5, days === 1 ? 13 : 10)
          .replace("T", " ") + (days === 1 ? ":00" : ""),
      count: buckets.get(t) ?? 0,
    };
  });
  return (
    <>
      <div className="grid grid-cols-2 gap-4 xl:grid-cols-4">
        {[
          { label: "Total jobs", value: total, Icon: Boxes },
          { label: "Completed", value: count("COMPLETED"), Icon: CheckCircle2 },
          {
            label: "Retry pending",
            value: count("RETRY_PENDING"),
            Icon: RotateCw,
          },
          { label: "Failed", value: count("FAILED"), Icon: CircleX },
        ].map(({ label, value, Icon }) => (
          <div className="panel metric" key={label}>
            <div className="row justify-between">
              {label}
              <Icon />
            </div>
            <strong>{value.toLocaleString()}</strong>
          </div>
        ))}
      </div>
      <div className="grid gap-4 lg:grid-cols-[minmax(0,2fr)_minmax(250px,1fr)]">
        <section className="panel min-w-0">
          <h2>Job volume</h2>
          <small>
            Created per {days === 1 ? "hour" : "day"} · UTC · partial first and
            last buckets
          </small>
          {total ? (
            <div className="h-60 mt-4">
              <ResponsiveContainer width="100%" height="100%" minWidth={1}>
                <BarChart data={series}>
                  <CartesianGrid vertical={false} stroke="#e7edf3" />
                  <XAxis
                    minTickGap={14}
                    dataKey="label"
                    fontSize={11}
                    tickLine={false}
                  />
                  <YAxis
                    width={38}
                    allowDecimals={false}
                    fontSize={12}
                    axisLine={false}
                    tickLine={false}
                  />
                  <Tooltip />
                  <Legend />
                  <Bar
                    isAnimationActive={false}
                    dataKey="count"
                    name="Jobs"
                    fill="#485acf"
                    radius={[4, 4, 0, 0]}
                    maxBarSize={40}
                  />
                </BarChart>
              </ResponsiveContainer>
            </div>
          ) : (
            <Empty />
          )}
        </section>
        <section className="panel">
          <h2>By status</h2>
          {total ? (
            stats.overview.map((s) => (
              <div className="breakdown" key={s.state}>
                <Badge value={s.state} />
                <b>{s.count}</b>
              </div>
            ))
          ) : (
            <Empty />
          )}
          {!!stats.types?.length && (
            <>
              <h3>By handler</h3>
              {stats.types.map((t) => (
                <div className="breakdown" key={t.type}>
                  <span>{human(t.type)}</span>
                  <progress
                    aria-label={human(t.type)}
                    max={total}
                    value={t.count}
                  />
                  <b>{t.count}</b>
                </div>
              ))}
            </>
          )}
        </section>
      </div>
    </>
  );
}
