CREATE TABLE jobs (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id),
    type varchar(32) NOT NULL CHECK (type IN ('REPORT_GENERATION','CSV_PROCESSING','NOTIFICATION','DEMO_TASK')),
    priority varchar(12) NOT NULL CHECK (priority IN ('HIGH','NORMAL','LOW')),
    state varchar(16) NOT NULL CHECK (state IN ('SCHEDULED','QUEUED','RUNNING','RETRY_PENDING','COMPLETED','FAILED','CANCELLED')),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    scheduled_at timestamptz,
    queued_at timestamptz,
    retry_at timestamptz,
    started_at timestamptz,
    finished_at timestamptz,
    attempt_count integer NOT NULL DEFAULT 0,
    max_attempts integer NOT NULL CHECK (max_attempts BETWEEN 1 AND 10),
    timeout_seconds integer NOT NULL CHECK (timeout_seconds BETWEEN 1 AND 300),
    failure_code varchar(64),
    failure_summary varchar(512),
    ownership_version bigint NOT NULL DEFAULT 0 CHECK (ownership_version >= 0),
    dispatch_version bigint NOT NULL DEFAULT 0 CHECK (dispatch_version >= 0),
    idempotency_key varchar(128) CHECK (length(idempotency_key) > 0),
    request_hash varchar(64) CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    replay_of_job_id bigint,
    UNIQUE (user_id, idempotency_key),
    UNIQUE (user_id, id),
    FOREIGN KEY (user_id, replay_of_job_id) REFERENCES jobs(user_id, id),
    CHECK (replay_of_job_id IS NULL OR replay_of_job_id <> id),
    CHECK ((idempotency_key IS NULL) = (request_hash IS NULL)),
    CHECK (attempt_count BETWEEN 0 AND max_attempts),
    CHECK (state <> 'SCHEDULED' OR scheduled_at IS NOT NULL),
    CHECK (state <> 'QUEUED' OR queued_at IS NOT NULL),
    CHECK (state <> 'RETRY_PENDING' OR retry_at IS NOT NULL),
    CHECK ((state IN ('COMPLETED','FAILED','CANCELLED')) = (finished_at IS NOT NULL))
);

CREATE INDEX jobs_user_history ON jobs (user_id, created_at DESC, id DESC);
CREATE INDEX jobs_history ON jobs (created_at DESC, id DESC);
CREATE INDEX jobs_failed ON jobs (created_at DESC, id DESC) WHERE state = 'FAILED';
CREATE INDEX jobs_due ON jobs (scheduled_at, id) WHERE state = 'SCHEDULED';
CREATE INDEX jobs_queue ON jobs (priority, queued_at, id) WHERE state = 'QUEUED';
CREATE INDEX jobs_retry ON jobs (retry_at, id) WHERE state = 'RETRY_PENDING';
