"""Observe durable promotions on fresh PostgreSQL connections during a local trial."""
import json
import subprocess
import time
from faults import dc, sql

container = dc("ps", "-q", "postgres")
first = int(sql("select coalesce(max(id),0) from jobs"))
seen = set()
# A bounded tail keeps probe cost independent of retained history. Reject
# incomplete samples by cross-checking the number of delayed IDs after drain.
query = f"""
select id, extract(epoch from clock_timestamp()-scheduled_at)*1000
from jobs where id>greatest({first},(select max(id) from jobs)-5000)
and scheduled_at is not null and idempotency_key like '%-measure-%'
and queued_at>statement_timestamp()-interval '5 seconds' and attempt_count<=1
"""
# Reuse the Docker transport only. Each probe opens a fresh database connection.
with subprocess.Popen(["docker", "exec", "-i", container, "psql", "-XqAt",
                       "-v", "ON_ERROR_STOP=1", "-U", "taskforge"],
                      text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as client:
    try:
        while True:
            start = time.monotonic()
            client.stdin.write("\\connect taskforge\n" + query + ";\n\\echo DONE\n")
            client.stdin.flush()
            for row in client.stdout:
                if row.strip() == "DONE":
                    break
                job, delay = row.strip().split("|")
                if job not in seen:
                    seen.add(job)
                    print(json.dumps(dict(job=job, upperMs=float(delay))), flush=True)
            else:
                raise RuntimeError("PostgreSQL observer disconnected")
            time.sleep(max(0, .1-(time.monotonic()-start)))
    except KeyboardInterrupt:
        pass
