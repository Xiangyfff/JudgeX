package com.judgex.repo;

import com.judgex.config.MyBatisConfig;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class LeaseRecoverySqlTest {

    @Test
    void expiredClaimCanFenceWorkerThatNeverStarted() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:lease-recovery;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE judge_tasks (id BIGINT, submission_id BIGINT, worker_id VARCHAR(64),"
                + " attempts INT, status VARCHAR(16), lease_expires_at TIMESTAMP, updated_at TIMESTAMP,"
                + " last_error VARCHAR(512))");
        jdbc.execute("CREATE TABLE submissions (id BIGINT, status VARCHAR(16), run_attempt INT,"
                + " verdict VARCHAR(16), compile_output VARCHAR(255), started_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE test_results (submission_id BIGINT)");
        var now = LocalDateTime.of(2026, 12, 11, 10, 0);
        jdbc.update("INSERT INTO judge_tasks (id, submission_id, worker_id, attempts, status, lease_expires_at)"
                + " VALUES (1, 2, 'worker', 1, 'ASSIGNED', ?)", now.plusSeconds(1));
        jdbc.update("INSERT INTO submissions (id, status, run_attempt, compile_output) VALUES (2, 'QUEUED', 0, 'old')");

        try (var session = new MyBatisConfig().sqlSessionFactory(ds).openSession()) {
            var tasks = session.getMapper(TaskMapper.class);
            var submissions = session.getMapper(SubmissionMapper.class);
            var lease = new TaskMapper.Lease(1, 2, "worker", 1);
            assertThat(tasks.lockExpired(lease, now)).isNull();
            assertThat(tasks.renewLease(1, 1, "worker", now.plusSeconds(45), now.plusSeconds(2))).isZero();
            assertThat(tasks.lockExpired(lease, now.plusSeconds(2))).isEqualTo(1L);
            assertThat(submissions.resetForRetry(2, 1)).isTrue();
            assertThat(submissions.compileOutput(2)).isNull();
            assertThat(tasks.requeue(1, "worker", 1)).isTrue();
            assertThat(submissions.markRunning(2, 1)).isZero();
            assertThat(tasks.tryClaim(1, "next", 45)).isTrue();
            assertThat(submissions.markRunning(2, 2)).isEqualTo(1);
            session.commit();
        }
    }
}
