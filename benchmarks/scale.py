"""Serial equal-backlog runs using the disposable monitored Compose project."""
import json
import os
from pathlib import Path
import subprocess
from faults import compose, dc, sql, wait

if __name__ == "__main__":
    if not __debug__ or dc("port", "web", "8080") != "127.0.0.1:"+os.environ["WEB_PORT"]:
        raise SystemExit("Require the isolated stack and enabled assertions")
    assert sql("select count(*) from schedules where state='ENABLED'") == "0"
    baseline = None
    for workers in (1, 2, 3):
        wait("select active_count from job_capacity where user_id is null", "0")
        dc("stop", "worker")
        output = subprocess.check_output(["node", "benchmarks/load.mjs"], text=True,
            env={**os.environ, "COUNT":"10000", "WARM":"0", "BURST":"1", "OWNERS":"40"})
        run = json.loads(output)
        print(output, flush=True)
        assert run["status"] == {"202":10000}
        prefix = run["run"]
        wait("select count(*) from jobs where state='QUEUED'", "10000", 180)
        wait("select count(*) from outbox_events where status<>'PUBLISHED'", "0", 300)
        dc("up", "-d", "--no-deps", "--no-build", "--scale", f"worker={workers}", "worker")
        wait("select active_count from job_capacity where user_id is null", "0", 1200)
        rate = float(sql(f"""select count(*)/extract(epoch from max(finished_at)-min(started_at))
            from jobs where idempotency_key like '{prefix}-%' and state='COMPLETED'
            having count(*)=10000"""))
        baseline = baseline or rate
        print(workers, rate, rate/(baseline*workers), flush=True)
        dc("cp", "benchmarks/report.sql", "postgres:/tmp/report.sql")
        with Path(prefix+"-measure.csv").open() as ledger:
            subprocess.run(compose+["exec","-T","postgres","psql","-U","taskforge","-f",
                                    "/tmp/report.sql"], stdin=ledger, check=True)
