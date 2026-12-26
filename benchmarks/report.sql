\set ON_ERROR_STOP on
CREATE TEMP TABLE ledger (key text PRIMARY KEY, code text, id bigint UNIQUE, ms float);
\copy ledger FROM PSTDIN CSV
BEGIN ISOLATION LEVEL REPEATABLE READ;
CREATE TEMP TABLE sample AS
 SELECT j.* FROM ledger l JOIN jobs j ON j.id=l.id AND j.idempotency_key=l.key WHERE code='202';
ANALYZE sample;
SELECT l.code, count(*) AS committed_without_202 FROM ledger l
 JOIN jobs j ON j.idempotency_key=l.key WHERE l.code<>'202' GROUP BY l.code;
SELECT code, count(*), percentile_cont(array[.5,.95,.99]) within group (order by ms) AS client_ms
 FROM ledger GROUP BY code;
SELECT state,count(*) FROM sample GROUP BY state;
SELECT count(*) AS missing FROM ledger l LEFT JOIN sample j ON j.id=l.id WHERE code='202' AND j.id IS NULL;
SELECT count(*) AS delayed, percentile_cont(array[.5,.95,.99]) within group
 (order by extract(epoch from (queued_at-scheduled_at))*1000) AS promotion_timestamp_ms
 FROM sample WHERE scheduled_at IS NOT NULL AND queued_at IS NOT NULL AND attempt_count<=1;
SELECT count(*) AS completed, count(*)/nullif(extract(epoch from max(finished_at)-min(started_at)),0) AS completions_per_second
 FROM sample WHERE state='COMPLETED';
SELECT a.outcome,count(*) FROM job_attempts a JOIN sample j ON a.job_id=j.id GROUP BY a.outcome;
SELECT count(*) AS inconsistent FROM sample j
 WHERE attempt_count<>(SELECT count(*) FROM job_attempts a WHERE a.job_id=j.id)
 OR (state='COMPLETED')<>EXISTS(SELECT FROM job_results r WHERE r.job_id=j.id)
 OR (state='COMPLETED')<>EXISTS(SELECT FROM job_results r JOIN job_attempts a ON a.id=r.attempt_id
 WHERE r.job_id=j.id AND a.outcome='COMPLETED');
SELECT count(*) AS outstanding FROM outbox_events WHERE status<>'PUBLISHED';
SELECT count(*) AS incorrect_capacity FROM job_capacity c WHERE active_count<>
 (SELECT count(*) FROM jobs j WHERE (c.user_id IS NULL OR c.user_id=j.user_id)
 AND state IN ('QUEUED','RUNNING','RETRY_PENDING','SCHEDULED'));
EXPLAIN (ANALYZE,BUFFERS) SELECT id FROM jobs WHERE state='SCHEDULED'
 AND scheduled_at<=statement_timestamp() ORDER BY scheduled_at,id LIMIT 100;
COMMIT;
