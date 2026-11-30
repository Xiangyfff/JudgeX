-- Fence every judge attempt with judge_tasks.attempts.
--
-- A reclaimed task is claimed with attempts + 1. Submission writes, case inserts and task
-- transitions all carry the attempt token, so an old worker that was only partitioned away
-- cannot finish or append results to the current attempt.

ALTER TABLE submissions
    ADD COLUMN run_attempt INT NOT NULL DEFAULT 0 AFTER status;

-- Existing databases may contain rows written before fencing was introduced. Keep the newest
-- case result before replacing the regular lookup index with the uniqueness invariant.
DELETE older
FROM test_results older
JOIN test_results newer
  ON older.submission_id = newer.submission_id
 AND older.ordinal = newer.ordinal
 AND older.id < newer.id;

ALTER TABLE test_results
    DROP INDEX ix_res_sub,
    ADD UNIQUE KEY uk_res_submission_ordinal (submission_id, ordinal);
