CREATE TABLE workers (
    id uuid PRIMARY KEY,
    instance_name varchar(128) NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('ACTIVE','DRAINING','STOPPED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_heartbeat_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    concurrency integer CHECK (concurrency BETWEEN 1 AND 64),
    active_slots integer NOT NULL DEFAULT 0 CHECK (active_slots BETWEEN 0 AND concurrency),
    draining_at timestamptz,
    CHECK (concurrency IS NOT NULL OR (status='STOPPED' AND active_slots=0))
);
CREATE INDEX workers_health ON workers(status,last_heartbeat_at);
CREATE INDEX workers_history ON workers(created_at DESC,id DESC);

-- The old process IDs are historical. No pre-upgrade executor can renew after cutover.
INSERT INTO workers(id,instance_name,status,created_at,last_heartbeat_at,concurrency)
SELECT worker_id,'pre-v6','STOPPED',min(started_at),max(coalesce(finished_at,started_at)),NULL
FROM job_attempts GROUP BY worker_id;

ALTER TABLE job_attempts ADD FOREIGN KEY(worker_id) REFERENCES workers(id);
ALTER TABLE job_attempts DROP CONSTRAINT job_attempts_outcome_check;
-- Select the original anonymous failure/outcome check by its referenced fields.
DO $$
DECLARE original name;
BEGIN
    SELECT conname INTO STRICT original FROM pg_constraint
    WHERE conrelid='job_attempts'::regclass AND contype='c'
      AND pg_get_constraintdef(oid) LIKE '%outcome%' AND pg_get_constraintdef(oid) LIKE '%failure_code%';
    EXECUTE format('ALTER TABLE job_attempts DROP CONSTRAINT %I',original);
END $$;
ALTER TABLE job_attempts
    ADD CHECK (outcome IN ('RUNNING','COMPLETED','FAILED','TIMED_OUT','ABANDONED')),
    ADD CHECK ((outcome IN ('FAILED','TIMED_OUT','ABANDONED')) = (failure_code IS NOT NULL));

ALTER TABLE jobs ADD COLUMN worker_id uuid REFERENCES workers(id),
    ADD COLUMN lease_until timestamptz, ADD COLUMN deadline_at timestamptz;
UPDATE jobs j SET worker_id=a.worker_id,deadline_at=a.deadline_at,
    lease_until=least(a.deadline_at,statement_timestamp())
FROM job_attempts a WHERE j.id=a.job_id AND j.state='RUNNING' AND a.outcome='RUNNING'
    AND j.attempt_count=a.attempt_number AND j.ownership_version=a.ownership_version;
ALTER TABLE jobs ADD CHECK (
    num_nonnulls(worker_id,lease_until,deadline_at)=CASE WHEN state='RUNNING' THEN 3 ELSE 0 END
    AND lease_until<=deadline_at);
CREATE INDEX jobs_expiry ON jobs(lease_until,id) WHERE state='RUNNING';
