import { useState } from "react";
import { useNavigate } from "react-router-dom";
import {
  priorities,
  types,
  type Job,
  type Schedule,
  type Template,
} from "../shared/contracts";
import { client, problem, request } from "../shared/api";
import { Select, notify } from "../shared/ui";
import { payload, recurrence } from "./validation";
export function TimingFields({ schedule }: { schedule?: Schedule }) {
  return (
    <>
      <label>
        Spring cron
        <input
          name="cron"
          required
          maxLength={256}
          defaultValue={schedule?.cron ?? "0 */5 * * * *"}
        />
        <small>Second · minute · hour · day · month · weekday</small>
      </label>
      <label>
        IANA time zone
        <input
          name="zone"
          required
          maxLength={128}
          defaultValue={schedule?.zone ?? "UTC"}
        />
      </label>
    </>
  );
}
export function Submit({ schedule }: { schedule?: Schedule }) {
  const [type, choose] = useState<Template["type"]>(
      schedule?.type ?? "DEMO_TASK",
    ),
    [mode, timing] = useState(schedule ? "RECURRING" : "IMMEDIATE");
  const [error, show] = useState(""),
    [busy, set] = useState(false);
  const navigate = useNavigate(),
    recurring = mode === "RECURRING";
  const initial = (schedule?.type === type ? schedule.payload : {}) as Record<
    string,
    string
  > & { rows?: { amount: number }[] };
  return (
    <form
      className="stack max-w-4xl"
      onSubmit={async (e) => {
        e.preventDefault();
        if (busy) return;
        const form = e.currentTarget,
          data = new FormData(form),
          get = (k: string) => String(data.get(k) ?? "");
        show("");
        let body;
        try {
          const input = payload(type, data);
          if (new TextEncoder().encode(JSON.stringify(input)).length > 65536)
            throw Error("Payload exceeds 64 KiB.");
          const timing = recurring
            ? recurrence(get("cron").trim(), get("zone").trim())
            : {
                timing: {
                  mode,
                  ...(mode === "DELAYED"
                    ? { delaySeconds: Number(get("delay")) }
                    : mode === "TIMESTAMP"
                      ? { at: new Date(get("at") + "Z").toISOString() }
                      : {}),
                },
              };
          body = {
            type,
            payload: input,
            priority: get("priority"),
            maxAttempts: Number(get("attempts")),
            timeoutSeconds: Number(get("timeout")),
            ...timing,
          };
        } catch (err) {
          return show(
            err instanceof Error ? err.message : "Check your inputs.",
          );
        }
        set(true);
        const base = recurring ? "/schedules" : "/jobs";
        try {
          const result = await request<Job | Schedule>(
            base + (schedule ? "/" + schedule.id : ""),
            schedule ? "PATCH" : "POST",
            body,
            undefined,
            get("key"),
          );
          if (form.isConnected) {
            void client.invalidateQueries();
            notify(
              schedule
                ? "Schedule updated"
                : recurring
                  ? "Schedule created"
                  : "Job accepted",
            );
            navigate(base + "/" + result.id);
          }
        } catch (err) {
          show(
            problem(err) +
              " Check history before resubmitting. Reuse the same key if supplied.",
          );
        } finally {
          set(false);
        }
      }}
    >
      <section className="panel stack">
        <h2>Handler & input</h2>
        <Select
          label="Handler"
          values={types}
          value={type}
          onChange={(e) => choose(e.target.value as Template["type"])}
        />
        <div className="grid gap-4 sm:grid-cols-2" key={type}>
          {type === "DEMO_TASK" && (
            <>
              <label>
                Duration (ms)
                <input
                  type="number"
                  name="duration"
                  required
                  min={0}
                  max={300000}
                  defaultValue={initial.durationMs ?? 500}
                />
              </label>
              <label>
                Fail first attempts
                <input
                  type="number"
                  name="fail"
                  min={0}
                  max={10}
                  defaultValue={initial.failFirstAttempts ?? 0}
                />
              </label>
            </>
          )}
          {type === "NOTIFICATION" && (
            <>
              <label>
                Simulated recipient
                <input
                  name="recipient"
                  required
                  maxLength={128}
                  defaultValue={initial.recipient}
                />
              </label>
              <label>
                Message
                <textarea
                  name="message"
                  required
                  maxLength={4096}
                  defaultValue={initial.message}
                />
              </label>
            </>
          )}
          {type === "CSV_PROCESSING" && (
            <label className="col-span-full">
              CSV with header
              <textarea
                name="csv"
                rows={5}
                required
                defaultValue={initial.csv}
                placeholder={"name,count\napples,2"}
              />
            </label>
          )}
          {type === "REPORT_GENERATION" && (
            <label className="col-span-full">
              Amounts (one decimal per line)
              <textarea
                name="amounts"
                rows={5}
                required
                defaultValue={initial.rows
                  ?.map((r) => JSON.stringify(r.amount))
                  .join("\n")}
              />
            </label>
          )}
        </div>
      </section>
      <section className="panel stack">
        <h2>Execution settings</h2>
        <div className="grid gap-4 sm:grid-cols-3">
          <Select
            label="Priority"
            values={priorities}
            name="priority"
            defaultValue={schedule?.priority}
          />
          <label>
            Timeout (seconds)
            <input
              type="number"
              name="timeout"
              required
              min={1}
              max={300}
              defaultValue={schedule?.timeoutSeconds ?? 30}
            />
          </label>
          <label>
            Maximum attempts
            <input
              type="number"
              name="attempts"
              required
              min={1}
              max={10}
              defaultValue={schedule?.maxAttempts ?? 3}
            />
          </label>
        </div>
        <div className="grid gap-4 sm:grid-cols-2">
          {!schedule && (
            <Select
              label="Timing"
              values={["IMMEDIATE", "DELAYED", "TIMESTAMP", "RECURRING"]}
              value={mode}
              onChange={(e) => timing(e.target.value)}
            />
          )}
          {mode === "DELAYED" && (
            <label>
              Delay (seconds)
              <input
                type="number"
                required
                name="delay"
                min={1}
                max={2147483647}
              />
            </label>
          )}
          {mode === "TIMESTAMP" && (
            <label>
              Run at (UTC)
              <input name="at" required type="datetime-local" step={1} />
            </label>
          )}
          {recurring ? (
            <TimingFields schedule={schedule} />
          ) : (
            <label>
              Idempotency key (optional)
              <input name="key" pattern="[!-~]+" maxLength={128} />
            </label>
          )}
        </div>
      </section>
      {error && <div role="alert">{error}</div>}
      <button className="primary self-start" disabled={busy}>
        {schedule
          ? "Save changes"
          : recurring
            ? "Create schedule"
            : "Submit job"}
      </button>
    </form>
  );
}
