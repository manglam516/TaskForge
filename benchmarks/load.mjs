// Node 24. One process per trial, pointed at a disposable local stack.
import { monitorEventLoopDelay } from "node:perf_hooks";
import { execFile } from "node:child_process";
import { randomUUID } from "node:crypto";
import { writeFileSync } from "node:fs";
import { setTimeout as sleep } from "node:timers/promises";

const base = "http://127.0.0.1:" + Number(process.env.WEB_PORT || 8088) + "/api/v1/";
const run = randomUUID();
const rate = Number(process.env.RATE || 210);
const clients = Number(process.env.CLIENTS || 32);
const owners = Number(process.env.OWNERS || 40);
const burst = process.env.BURST === "1";
const tokens = [];
async function post(path, body, token, key) {
  const headers = {"Content-Type": "application/json"};
  if (token) headers.Authorization = "Bearer " + token;
  if (key) headers["Idempotency-Key"] = key;
  const response = await fetch(base + path, {
    method: "POST", headers, body: JSON.stringify(body), signal: AbortSignal.timeout(15000)
  });
  const text = await response.text();
  return [response.status, text];
}
for (let i = 0; i < owners; i++) {
  const account = {email: run + "-" + i + "@example.test", password: randomUUID()};
  if ((await post("auth/register", account))[0] !== 201) throw Error("registration");
  const [code, raw] = await post("auth/login", account);
  if (code !== 200) throw Error("login");
  tokens.push(JSON.parse(raw).accessToken);
}
// Optional disposable Postgres container. Default lab quotas only.
let blocked = false, sampling = false;
const db = process.env.BENCH_POSTGRES;
function sample() {
  if (sampling) return;
  sampling = true;
  const query = `select max(active_count) filter(where user_id is null),
    max(active_count) filter(where user_id is not null),
    (select count(*) from outbox_events where status in ('PENDING','CLAIMED'))
    from job_capacity`;
  execFile("docker", ["exec", db, "psql", "-U", "taskforge", "-Atc", query],
    {timeout: 5000}, (error, value) => {
      sampling = false;
      const [active, maxOwner, outbox] = value.trim().split("|").map(Number);
      blocked = !!error || !Number.isFinite(maxOwner) || active >= 18000 || maxOwner >= 900;
      console.error(JSON.stringify({at:Date.now(),active,maxOwner,outbox,blocked}));
    });
}
const sampler = db && !burst ? setInterval(sample, 2000) : null;
async function trial(label, count) {
  if (!count) return;
  const ledger = [], times = [], status = {};
  let next = 0, missed = 0, throttled = 0;
  const loop = monitorEventLoopDelay({resolution: 10});
  loop.enable();
  const start = performance.now();
  async function submit() {
    while (next < count) {
      const i = next++;
      const due = start + i * 1000 / rate;
      if (!burst) {
        const waitMs = due - performance.now();
        if (waitMs > 0) await sleep(waitMs);
        if (blocked) { throttled++; continue; }
        if (performance.now() - due > 100) { missed++; continue; }
      }
      const body = {type: "DEMO_TASK", payload: {durationMs: 10}};
      if ((i + Math.floor(i / (5 * owners))) % 5 === 0)
        body.timing = {mode: "DELAYED", delaySeconds: 5};
      const key = run + "-" + label + "-" + i;
      const before = performance.now();
      const [code, raw] = await post("jobs", body, tokens[i % owners], key)
        .catch(() => ["transport", ""]);
      const ms = performance.now() - before;
      status[code] = (status[code] || 0) + 1;
      if (code === 202) times.push(ms);
      ledger.push([key, code, code === 202 ? JSON.parse(raw).id : "", ms].join(","));
    }
  }
  await Promise.all(Array.from({length: clients}, submit));
  const seconds = Math.max((performance.now() - start) / 1000, burst ? 0 : count / rate);
  loop.disable();
  times.sort((a,b) => a-b);
  const pct = p => times[Math.ceil(times.length*p)-1] ?? null;
  writeFileSync(run + "-" + label + ".csv", ledger.length ? ledger.join("\n") + "\n" : "", {flag:"wx"});
  console.log(JSON.stringify({run,label,clients,owners,rate,burst,count,seconds,missed,throttled,status,
    freshPerSecond: times.length/seconds, errorFraction: ledger.length ? 1-times.length/ledger.length : null,
    eventLoopMs: [loop.percentile(50)/1e6, loop.percentile(95)/1e6, loop.percentile(99)/1e6],
    acceptedMs: [pct(.5),pct(.95),pct(.99)]}));
}
await trial("warm", Number(process.env.WARM ?? 120*rate));
await trial("measure", Number(process.env.COUNT || 600*rate));
if (sampler) clearInterval(sampler);
