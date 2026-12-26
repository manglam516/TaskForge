# TaskForge dashboard

Phase 9 is complete. Verified cumulative progress is 95%. See [the roadmap](DEVELOPMENT_ROADMAP.md), [ADR 010](ARCHITECTURE_DECISIONS.md#adr-010--polling-react-dashboard) and [HTTP contracts](API.md).

## Run locally

Start the [development backend](../README.md#run-the-development-foundation) with an execution-capable topology. Use Node 26 with npm 11 and a current browser supporting JSON.rawJSON and JSON.parse reviver source text for exact report decimals.

```sh
cd frontend
npm ci
npm run dev
```

Open the printed loopback URL. Vite forwards only /api/v1/ to the API on 127.0.0.1 port 8080. To select another trusted local API, export TASKFORGE_API_ORIGIN before starting Vite. Copy [the public example](../frontend/.env.example) to frontend/.env.local to change VITE_POLL_MS. It defaults to 5000 with a minimum interval of 1000. Restart Vite or rebuild after changes. Never put secrets in VITE_ variables.

## Design

```mermaid
flowchart LR
  Browser[React routes] --> Forms[Commands and confirmations]
  Browser --> Views[Query observers]
  Forms --> Axios
  Views --> Axios
  Axios --> Proxy[Vite or Nginx]
  Proxy --> API[TaskForge REST API]
  API --> Owner[Owner resources]
  API --> Admin[Administrator resources]
```

- [App](../frontend/src/App.tsx) gates the entire workspace on login and /auth/me. Navigation collapses below 951 px. Tables scroll within their panels.
- [Auth](../frontend/src/auth/Login.tsx) separates account registration from sign-in. The JWT lives only in module memory. Reload requires sign-in. Sign-out, expiry, authenticated 401 and 403 responses clear credentials and cached queries. There is no refresh or server revocation endpoint. An issued token may remain valid until expiration. Use HTTPS outside loopback.
- [Shared code](../frontend/src/shared/api.ts) coordinates Axios reads and commands. [Contracts](../frontend/src/shared/contracts.ts) preserve string IDs. [UI components](../frontend/src/shared/ui.tsx) centralize filters, pagination, dialogs, notices and errors. ProblemDetail status, bounded codes and UUID references give diagnostic context without printing arbitrary server details. Authorized job views can contain sensitive input and results. Avoid sharing screenshots, traces or logs from live accounts.
- [Jobs](../frontend/src/jobs/Jobs.tsx), [submission](../frontend/src/jobs/Submit.tsx) and [schedules](../frontend/src/jobs/Schedules.tsx) reuse the same lifecycle and template controls. Tailwind and shared CSS provide responsive grids, focus styles and text-labelled badges. React Router keeps filters and offsets in the URL. Form edits remain local.
- [Monitoring](../frontend/src/monitoring/Overview.tsx) lazy-loads Recharts to reduce initial JavaScript. [Administration](../frontend/src/monitoring/Admin.tsx) exposes account status and worker health. The server authorizes every request. Grafana, metrics and broker access stay outside the SPA.

TanStack Query adds a dependency but coordinates caching, visibility, focus recovery and cancellation across routes. Independent component timers would require separate race handling. REST polling trades update latency for ordinary HTTP infrastructure. Monitoring reads share a query by URL or analytics scope and range. Refresh waits for idle requests. Hidden tabs suspend periodic reads, and unmount aborts obsolete requests. Terminal job detail and result reads stop periodic refresh. Use the refresh button to recheck active queries. A failed refresh retains the previous data with a warning. Network and server failures retry on subsequent polling cycles. Commands have no automatic retries.

## Owner walkthrough

1. Register with a unique email and a password of at least 12 characters and at most 72 UTF-8 bytes. Sign in and check Account.
2. Select New job. Try Demo task with one initial failure and three attempts. Observe retry eligibility, attempt outcomes and committed output. Reports accept one decimal per line. CSV expects unquoted rows with headers. Notifications are simulated.
3. Choose immediate, a delay in seconds or a UTC timestamp. Set priority, timeout, attempt budget and an optional idempotency key. After an uncertain response check My jobs and reuse the same key with the same request. Unkeyed submission, replay and schedule creation can produce duplicates if manually repeated.
4. Filter by state, handler, priority or UTC date range. The upper date bound is exclusive. Displayed timestamps use the browser's local zone unless marked UTC. Cancel queued, scheduled or retry-pending work. Replay a failed job to create a separate job.
5. Choose recurring for a six-field Spring cron with a fixed second and an IANA zone. Open Schedules to pause, edit or resume and inspect generated jobs and skipped, deferred or coalesced decisions. Resume and timing changes reset the cursor. See [scheduling semantics](SCHEDULING.md).
6. Change the overview period to inspect creation volumes and current outcomes. Missing UTC buckets show zero. First and last buckets may be partial. The three owner reads can observe slightly different snapshots. Retry pending counts current jobs, not historical retry attempts.

![Owner overview with executed jobs](frontend-overview.png)

## Administrator walkthrough

Use the [bootstrap procedure](API.md#initial-administrator) on a disposable instance. Sign in and open System overview, then All jobs or Dead letters. Filter by owner, inspect failures and retry history, cancel eligible work or replay for the original owner. Users supports enabling and disabling other accounts. Workers shows last heartbeat, reported slot usage and health. Schedule management remains personal. System analytics supplies state totals and creation volume. Historical retry totals and runtime percentiles are unavailable through these APIs.

![Administrator worker registry](frontend-workers.png)

## Build and verify

```sh
npm run typecheck
npm run lint
npm test
npm run build
npm audit
npx playwright install chromium
npm run e2e
```

Vitest and React Testing Library exercise forms, roles, queries and failures. Playwright requires a running disposable environment. Export TF_UI_URL for the UI origin if different from http://127.0.0.1:5173. Supply TF_TEST_ADMIN and TF_TEST_PASSWORD through the test process environment. Without credentials the browser workflows skip. They register users, change account status, execute jobs and create schedules. Set TF_SCREENSHOTS=1 only on isolated test data to regenerate the guide images. Remove the disposable environment afterwards. Scan changed sources with Gitleaks in directory mode using --redact.

For a production-build check, serve frontend/dist at /usr/share/nginx/html and mount [nginx.conf](../frontend/nginx.conf) as /etc/nginx/conf.d/default.conf in an unprivileged Nginx container. Listen on container port 8080 and bind only to loopback during testing. Resolve api to the backend on port 8080 or change the upstream in a temporary copy. The SPA fallback handles direct links. Only versioned API requests use the upstream.

## Verification evidence

Implementation `743139c` passed [hosted backend verification](https://github.com/manglam516/TaskForge/actions/runs/51921100850). The frontend checks ran locally against the production bundle served by Nginx.

- Clean npm installation, TypeScript, ESLint, 21 Vitest tests and the production build passed. Java 21 Maven clean verification passed 92 tests without failures, errors or skips.
- Three Chromium journeys exercised real job execution for all handlers, one-time timing modes, a generated recurring job, cancellation, replay, worker monitoring, account controls and same-tab user isolation. The outage and expired-session cases used intercepted 503 and 401 responses.
- Desktop, tablet and phone checks at 1440, 820 and 390 pixels found no page overflow. Wide tables scroll locally. Automated accessibility checks covered representative screens and keyboard checks included the mobile menu. Other browser engines remain unverified.
- npm audit, Trivy dependency scans and Gitleaks reported no findings in the checked dependencies and changes. These checks do not cover container image advisories.

## Troubleshooting

- **502 or service unavailable** — Check the proxy target, API readiness and network. Retry reads after recovery. A 15-second client timeout can leave command outcomes uncertain.
- **Jobs remain queued** — Check the execution roles and dispatch pipeline. Acceptance precedes worker completion.
- **Unexpected sign-in** — Reload and session expiry clear in-memory access. Check account status with an administrator.
- **Missing jobs** — Check the workspace, filters, UTC boundaries and page offset. Owners cannot inspect other users' jobs through personal routes.

### Packaged dashboard

The [production build](../frontend/Dockerfile) uses npm ci and Vite, then serves the static bundle as UID 101. The [Nginx configuration](../frontend/nginx.conf) supports deep links, rejects management paths and proxies /api/v1/ to the Compose API. Follow [the deployment guide](DEPLOYMENT.md) to run the browser suite against this gateway with TF_UI_URL set to its loopback origin.
