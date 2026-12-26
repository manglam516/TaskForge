"""Run only against an idle disposable local distributed project with one worker."""
import json
import os
import subprocess
import time
import urllib.error
import urllib.request
import uuid

project = os.environ["FAULT_PROJECT"]
if not project.startswith("tf10isolated") or os.environ.get("DOCKER_HOST"):
    raise SystemExit("Require an isolated tf10isolated* project and local Docker")
compose = ["docker", "compose", "--env-file", "/dev/null", "-p", project,
           "-f", "compose.yaml", "-f", "compose.workers.yaml", "-f", "compose.monitoring.yaml"]
origin = "http://127.0.0.1:" + str(int(os.environ["WEB_PORT"])) + "/api/v1/"
token = None


def dc(*args):
    return subprocess.check_output(compose + list(args), text=True).strip()


def sql(query):
    return dc("exec", "-T", "postgres", "psql", "-U", "taskforge", "-Atc", query)


def post(path, body=None, expected=202, key=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    data = json.dumps(body).encode() if body else b""
    req = urllib.request.Request(origin + path, data, headers)
    try:
        with urllib.request.urlopen(req, timeout=20) as response:
            assert response.status == expected
            return json.load(response)
    except urllib.error.HTTPError as exc:
        if exc.code != expected:
            raise


def wait(query, value, timeout=100):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if sql(query) == value:
            return time.monotonic()
        time.sleep(.25)
    raise TimeoutError(query)


def demo(duration=10, failures=0, attempts=3):
    return dict(type="DEMO_TASK", timeoutSeconds=100, maxAttempts=attempts,
                payload=dict(durationMs=duration, failFirstAttempts=failures))


def state(job):
    return f"select state from jobs where id={int(job)}"


def outage(service, action):
    dc("stop", service)
    try:
        action()
    finally:
        dc("start", service)


if __name__ == "__main__":
    if not __debug__ or len(dc("ps", "-q", "worker").splitlines()) != 1:
        raise SystemExit("Require assertions and one worker")
    assert dc("port", "web", "8080") == origin.split("/")[2]
    account = dict(email=str(uuid.uuid4())+"@example.test", password=str(uuid.uuid4()))
    owner = int(post("auth/register", account, 201)["id"])
    token = post("auth/login", account, 200)["accessToken"]
    print("owner", owner, flush=True)
    bounds = []
    for action in ("pause", "kill"):
        job = int(post("jobs", demo(35000, 0, 1))["id"])
        wait(state(job), "RUNNING")
        start = time.monotonic()
        dc(action, "worker")
        try:
            observed = wait(f"""select a.outcome from jobs j join job_attempts a on j.id=a.job_id
                where j.id={job} and j.worker_id is null and j.state='FAILED'""", "ABANDONED")
            bounds.append(observed-start)
            print(action, job, "recovery upper bound seconds", observed-start, flush=True)
        finally:
            dc("unpause" if action == "pause" else "start", "worker")
    key = str(uuid.uuid4())
    outage("postgres", lambda: post("jobs", demo(), 503, key))
    dc("up", "-d", "--wait", "--no-build", "--scale", "worker=2", "--scale", "scheduler=2",
       "--scale", "recovery=2")
    job = post("jobs", demo(), key=key)["id"]
    wait(state(job), "COMPLETED")
    print("database restored", job, flush=True)

    event = sql(f"""select job_id||'|'||json_build_object('schemaVersion',1,'eventId',id,
        'jobId',job_id::text,'dispatchVersion',dispatch_version,'priority',priority,'queuedAt',queued_at)
        from outbox_events where job_id={int(job)}""")
    subprocess.run(compose + ["exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-producer.sh",
        "--bootstrap-server", "kafka:29092", "--topic", "taskforge.jobs.dispatch",
        "--reader-property", "parse.key=true", "--reader-property", "key.separator=|"],
        check=True, text=True, input=event+"\n")
    cron = f"{(int(time.time())+8)%60} * * * * *"
    schedule = int(post("schedules", dict(demo(70000), cron=cron), 201)["id"])
    print("recurring schedule", schedule, flush=True)

    def backlog():
        for _ in range(10):
            post("jobs", demo())
        wait(f"select count(*) from outbox_events o join jobs j on j.id=o.job_id where j.user_id={owner} and j.schedule_id is null and o.status<>'PUBLISHED'", "10")

    outage("kafka", backlog)
    wait("select count(*) from outbox_events where status<>'PUBLISHED'", "0")
    print("broker drained", flush=True)
    dc("stop", "prometheus", "grafana")
    try:
        failed = post("jobs", demo(10, 2, 2))["id"]
        wait(state(failed), "FAILED")
        replay = post(f"jobs/{failed}/replay")["id"]
        wait(state(replay), "FAILED")
        print("monitoring offline, exhaustion and replay", failed, replay, flush=True)
    finally:
        dc("start", "prometheus", "grafana")
    wait(f"select count(*) from schedule_events where schedule_id={schedule} and kind='SKIPPED'", "1", 140)
    post(f"schedules/{schedule}/pause", expected=200)
    assert sql(f"select count(*) from jobs where schedule_id={schedule}") == "1"
    assert sql(f"select attempt_count from jobs where id={int(job)}") == "1"
    wait("select active_count from job_capacity where user_id is null", "0")
    accounting = sql(f"""select state,count(*),sum(attempt_count),count(r.job_id)
        from jobs j left join job_results r on r.job_id=j.id where user_id={owner} group by state order by state""")
    print(accounting)
    assert accounting.splitlines() == ["COMPLETED|12|12|12", "FAILED|4|6|0"]
    assert sql(f"""select count(*) from jobs j where user_id={owner} and
        attempt_count<>(select count(*) from job_attempts a where a.job_id=j.id)""") == "0"
    assert sql("select count(*) from job_capacity where active_count<>0") == "0"
    wait("select count(*) from outbox_events where status<>'PUBLISHED'", "0")
    assert max(bounds) <= 45, bounds
