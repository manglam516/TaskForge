CREATE TABLE schedules (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id),
    cron varchar(256) NOT NULL,
    zone varchar(128) NOT NULL,
    state varchar(12) NOT NULL CHECK (state IN ('ENABLED','PAUSED')),
    type varchar(32) NOT NULL CHECK (type IN ('REPORT_GENERATION','CSV_PROCESSING','NOTIFICATION','DEMO_TASK')),
    priority varchar(12) NOT NULL CHECK (priority IN ('HIGH','NORMAL','LOW')),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload)='object'),
    timeout_seconds integer NOT NULL CHECK (timeout_seconds BETWEEN 1 AND 300),
    max_attempts integer NOT NULL CHECK (max_attempts BETWEEN 1 AND 10),
    next_fire_at timestamptz NOT NULL,
    next_check_at timestamptz NOT NULL CHECK (next_check_at >= next_fire_at),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    UNIQUE(user_id,id)
);
CREATE INDEX schedules_due ON schedules(next_check_at,id) WHERE state='ENABLED';
CREATE INDEX schedules_history ON schedules(user_id,created_at DESC,id DESC);

ALTER TABLE jobs ADD COLUMN schedule_id bigint, ADD COLUMN occurrence_at timestamptz,
    ADD FOREIGN KEY (user_id,schedule_id) REFERENCES schedules(user_id,id),
    ADD CHECK ((schedule_id IS NULL) = (occurrence_at IS NULL)),
    ADD CHECK (schedule_id IS NULL OR replay_of_job_id IS NULL),
    ADD UNIQUE(schedule_id,occurrence_at);
CREATE UNIQUE INDEX jobs_active_child ON jobs(schedule_id)
    WHERE schedule_id IS NOT NULL AND state IN ('SCHEDULED','QUEUED','RUNNING','RETRY_PENDING');
CREATE INDEX jobs_schedule_history ON jobs(schedule_id,created_at DESC,id DESC) WHERE schedule_id IS NOT NULL;

CREATE TABLE schedule_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    schedule_id bigint NOT NULL REFERENCES schedules(id),
    kind varchar(16) NOT NULL CHECK (kind IN ('SKIPPED','COALESCED','DEFERRED')),
    occurrence_at timestamptz NOT NULL,
    range_end timestamptz NOT NULL CHECK (range_end >= occurrence_at),
    reason varchar(32) NOT NULL,
    metadata jsonb NOT NULL DEFAULT '{}',
    created_at timestamptz NOT NULL DEFAULT statement_timestamp()
);
CREATE INDEX schedule_events_history ON schedule_events(schedule_id,created_at DESC,id DESC);
