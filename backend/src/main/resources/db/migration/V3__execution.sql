CREATE TABLE job_attempts (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_id bigint NOT NULL REFERENCES jobs(id),
    attempt_number integer NOT NULL CHECK (attempt_number BETWEEN 1 AND 10),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    worker_id uuid NOT NULL,
    ownership_version bigint NOT NULL CHECK (ownership_version > 0),
    started_at timestamptz NOT NULL,
    deadline_at timestamptz NOT NULL CHECK (deadline_at > started_at),
    finished_at timestamptz,
    outcome varchar(16) NOT NULL CHECK (outcome IN ('RUNNING','COMPLETED','FAILED','TIMED_OUT')),
    failure_code varchar(64),
    failure_summary varchar(512),
    UNIQUE (job_id, attempt_number),
    UNIQUE (job_id, id),
    CHECK ((outcome='RUNNING') = (finished_at IS NULL)),
    CHECK ((outcome IN ('FAILED','TIMED_OUT')) = (failure_code IS NOT NULL)),
    CHECK ((failure_code IS NULL) = (failure_summary IS NULL))
);

CREATE UNIQUE INDEX one_running_attempt ON job_attempts(job_id) WHERE outcome='RUNNING';

CREATE TABLE job_results (
    job_id bigint PRIMARY KEY REFERENCES jobs(id),
    attempt_id bigint NOT NULL,
    result jsonb NOT NULL CHECK (jsonb_typeof(result)='object'),
    committed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (job_id, attempt_id) REFERENCES job_attempts(job_id, id)
);
