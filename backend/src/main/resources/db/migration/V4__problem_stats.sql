-- Problem counters live in their own table so the problem list never aggregates
-- submissions at read time. The counters are maintained inside the same MySQL
-- transaction that writes the submission (create) or its terminal verdict (AC),
-- so this table is still just a projection of submissions — it can be rebuilt
-- from scratch at any time with the INSERT ... SELECT below.
CREATE TABLE problem_stats (
    problem_id  BIGINT   NOT NULL,
    submissions BIGINT   NOT NULL DEFAULT 0,
    accepted    BIGINT   NOT NULL DEFAULT 0,
    updated_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
                         ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (problem_id),
    CONSTRAINT fk_stats_problem
        FOREIGN KEY (problem_id) REFERENCES problems (id)
        ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

-- One-off backfill from the rows that already exist. Problems without any
-- submission get a zero row as well, so admins can see them consistently.
INSERT INTO problem_stats (problem_id, submissions, accepted)
SELECT p.id,
       COUNT(s.id),
       COALESCE(SUM(CASE WHEN s.verdict = 'AC' THEN 1 ELSE 0 END), 0)
FROM problems p
LEFT JOIN submissions s ON s.problem_id = p.id
GROUP BY p.id;
