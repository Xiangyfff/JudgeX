-- Repair legacy tasks closed before the verdict committed. Let the existing recovery
-- transaction fence partial results and enforce the retry budget, including dead letters.
UPDATE judge_tasks t JOIN submissions s ON s.id = t.submission_id
SET t.status = 'ASSIGNED', t.worker_id = 'legacy-recovery',
    t.attempts = GREATEST(1, t.attempts, s.run_attempt),
    t.lease_expires_at = '2000-01-01 00:00:00', t.updated_at = CURRENT_TIMESTAMP,
    s.run_attempt = IF(s.status = 'RUNNING', GREATEST(1, t.attempts, s.run_attempt), 0)
WHERE t.status IN ('DONE', 'DEAD') AND s.status IN ('QUEUED', 'RUNNING');
