-- Only the current statement and test data are available for pre-migration submissions.
ALTER TABLE problems ADD current_version BIGINT NOT NULL DEFAULT 0;
CREATE TABLE problem_versions (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    problem_id BIGINT NOT NULL,
    version_no BIGINT NOT NULL,
    slug VARCHAR(64) NOT NULL,
    title VARCHAR(128) NOT NULL,
    statement TEXT NOT NULL,
    time_limit_ms INT NOT NULL,
    memory_limit_mb INT NOT NULL,
    judge_mode VARCHAR(16) NOT NULL,
    signature VARCHAR(200),
    UNIQUE KEY ux_version (problem_id, version_no),
    FOREIGN KEY (problem_id) REFERENCES problems(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE problem_version_cases (
    version_id BIGINT NOT NULL,
    case_id BIGINT NOT NULL,
    ordinal INT NOT NULL,
    input TEXT NOT NULL,
    expected_output TEXT NOT NULL,
    points INT NOT NULL,
    hidden TINYINT(1) NOT NULL,
    PRIMARY KEY (version_id, case_id),
    KEY ix_version_order (version_id, ordinal),
    FOREIGN KEY (version_id) REFERENCES problem_versions(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

UPDATE problems SET current_version = 1;
INSERT INTO problem_versions (problem_id, version_no, slug, title, statement, time_limit_ms, memory_limit_mb, judge_mode, signature)
SELECT id, current_version, slug, title, statement, time_limit_ms, memory_limit_mb, judge_mode, signature
FROM problems;
INSERT INTO problem_version_cases (version_id, case_id, ordinal, input, expected_output, points, hidden)
SELECT v.id, tc.id, tc.ordinal, tc.input, tc.expected_output, tc.points, tc.hidden
FROM test_cases tc
JOIN problems p ON p.id = tc.problem_id
JOIN problem_versions v ON v.problem_id = p.id AND v.version_no = p.current_version;
ALTER TABLE submissions ADD problem_version_id BIGINT;
UPDATE submissions s JOIN problem_versions v ON v.problem_id = s.problem_id AND v.version_no = 1
SET s.problem_version_id = v.id;
ALTER TABLE submissions MODIFY problem_version_id BIGINT NOT NULL,
    ADD CONSTRAINT fk_submission_version FOREIGN KEY (problem_version_id) REFERENCES problem_versions(id);
