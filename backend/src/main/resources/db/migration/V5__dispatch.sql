ALTER TABLE jobs
    ADD COLUMN published_partition integer CHECK (published_partition >= 0),
    ADD COLUMN published_offset bigint CHECK (published_offset >= 0),
    ADD COLUMN published_at timestamptz,
    ADD COLUMN next_reconcile_at timestamptz,
    ADD COLUMN repair_count integer NOT NULL DEFAULT 0 CHECK (repair_count >= 0),
    ADD CHECK (num_nonnulls(published_partition,published_offset,published_at) IN (0,3));

CREATE TABLE outbox_events (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    job_id bigint NOT NULL REFERENCES jobs(id),
    dispatch_version bigint NOT NULL CHECK (dispatch_version > 0),
    schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version = 1),
    priority varchar(12) NOT NULL CHECK (priority IN ('HIGH','NORMAL','LOW')),
    queued_at timestamptz NOT NULL,
    status varchar(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','CLAIMED','PUBLISHED')),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    claim_owner uuid,
    claim_token uuid,
    claim_until timestamptz,
    publish_attempts bigint NOT NULL DEFAULT 0 CHECK (publish_attempts >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    last_error_code varchar(40),
    published_at timestamptz,
    UNIQUE(job_id,dispatch_version),
    CHECK (num_nonnulls(claim_token,claim_owner,claim_until) = CASE WHEN status='CLAIMED' THEN 3 ELSE 0 END),
    CHECK ((status='PUBLISHED') = (published_at IS NOT NULL))
);
CREATE INDEX outbox_pending ON outbox_events(priority,next_attempt_at,job_id) WHERE status='PENDING';
CREATE INDEX outbox_expired ON outbox_events(claim_until,id) WHERE status='CLAIMED';
CREATE INDEX outbox_cleanup ON outbox_events(published_at,id) WHERE status='PUBLISHED';
CREATE INDEX jobs_reconcile ON jobs(next_reconcile_at,id) WHERE state='QUEUED';

-- All queue entry points, including bulk promotion, share this invariant.
CREATE FUNCTION prepare_dispatch() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' OR OLD.state <> 'QUEUED' THEN
        NEW.dispatch_version := CASE WHEN TG_OP='INSERT' THEN 1 ELSE OLD.dispatch_version+1 END;
        NEW.repair_count := 0;
        NEW.next_reconcile_at := statement_timestamp();
    ELSIF NEW.dispatch_version = OLD.dispatch_version THEN
        RETURN NEW;
    ELSIF NEW.dispatch_version <> OLD.dispatch_version+1 THEN
        RAISE EXCEPTION 'Invalid dispatch generation';
    END IF;
    NEW.published_partition := NULL;
    NEW.published_offset := NULL;
    NEW.published_at := NULL;
    RETURN NEW;
END $$;

CREATE TRIGGER prepare_queue BEFORE INSERT OR UPDATE OF state,dispatch_version ON jobs
    FOR EACH ROW WHEN (NEW.state='QUEUED') EXECUTE FUNCTION prepare_dispatch();

CREATE FUNCTION enqueue_dispatch() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' OR NEW.dispatch_version <> OLD.dispatch_version THEN
        INSERT INTO outbox_events(job_id,dispatch_version,priority,queued_at)
        VALUES (NEW.id,NEW.dispatch_version,NEW.priority,NEW.queued_at);
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER enqueue_job AFTER INSERT OR UPDATE OF state,dispatch_version ON jobs
    FOR EACH ROW WHEN (NEW.state='QUEUED') EXECUTE FUNCTION enqueue_dispatch();

-- Upgrade existing queue entries in place, without reserving capacity again.
UPDATE jobs SET dispatch_version=dispatch_version+1,next_reconcile_at=statement_timestamp()
WHERE state='QUEUED';
ALTER TABLE jobs ADD CHECK (state <> 'QUEUED' OR (dispatch_version > 0 AND next_reconcile_at IS NOT NULL));
