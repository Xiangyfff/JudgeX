package com.judgex.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.judgex.config.JudgexProps;
import com.judgex.config.MyBatisConfig;
import com.judgex.repo.ProblemVersionMapper;
import com.judgex.repo.SubmissionMapper;
import com.judgex.repo.TaskMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JudgeLifecycleMySqlIT {
    @EnableTransactionManagement
    static class Transactions {}

    private static final String NAME = "jx_lifecycle_" + UUID.randomUUID().toString().replace("-", "");
    private static JdbcTemplate admin;
    private static JdbcTemplate db;
    private static AnnotationConfigApplicationContext ctx;
    private static TransactionTemplate tx;

    @BeforeAll
    static void create() {
        String url = "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("JX_IT_PORT")) + "/";
        String params = "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
        String password = System.getenv("JX_IT_PASS");
        admin = new JdbcTemplate(new DriverManagerDataSource(url + params, "root", password));
        admin.execute("CREATE DATABASE " + NAME + " CHARACTER SET utf8mb4");
        var ds = new DriverManagerDataSource(url + NAME + params, "root", password);
        db = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).target("4").load().migrate();
        db.update("INSERT INTO users (username,password_hash,display_name,role) VALUES ('it','x','it','USER')");
        db.update("INSERT INTO submissions (user_id,problem_id,language,source_code,status,run_attempt)"
                + " VALUES (1,1,'java','x','RUNNING',1)");
        db.update("INSERT INTO judge_tasks (submission_id,status,attempts) VALUES (1,'DONE',1)");
        Flyway.configure().dataSource(ds).load().migrate();
        var manager = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(manager);
        ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(DataSource.class, () -> ds);
        ctx.registerBean(DataSourceTransactionManager.class, () -> manager);
        ctx.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        ctx.registerBean(JudgexProps.class, () -> new JudgexProps("test", 1,
                new JudgexProps.Worker("node", 1, true, 1000, 45, 100, 5000),
                null, null, null, new JudgexProps.Mq(true, "", "results", "", "",
                "", "", "", "", 1, 3), null));
        ctx.register(Transactions.class, MyBatisConfig.class, ResultService.class,
                TaskRecoveryService.class, ProblemVersionService.class);
        ctx.refresh();
    }

    @AfterAll
    static void close() {
        if (ctx != null) ctx.close();
        if (admin != null) admin.execute("DROP DATABASE IF EXISTS " + NAME);
    }

    @Test
    void migrationRecoversStuckTaskAndRejectsLateVerdict() {
        var tasks = ctx.getBean(TaskMapper.class);
        var recovery = ctx.getBean(TaskRecoveryService.class);
        var subs = ctx.getBean(SubmissionMapper.class);
        var row = subs.find(1).orElseThrow();
        assertThat(row.totalCases()).isPositive();
        var lease = tasks.expiredLeases(1).get(0);
        assertThat(recovery.recover(lease)).isEqualTo(TaskRecoveryService.Outcome.REQUEUED);
        assertThat(recovery.claim(1, "node", 45).attempts()).isEqualTo(2);
        assertThat(subs.markRunning(1, 2)).isOne();
        assertThat(ctx.getBean(ResultService.class).finishClaim(row, "AC", 100, null, 10, 1)).isFalse();
        assertThat(subs.statusOf(1)).isEqualTo("RUNNING");
        assertThat(ctx.getBean(ResultService.class).finishClaim(row, "WA", 0, null, 10, 2)).isTrue();
    }

    @Test
    void errorsInEitherLastWriteRollBackEverything() {
        var subs = ctx.getBean(SubmissionMapper.class);
        var results = ctx.getBean(ResultService.class);
        long id = subs.insert(1, 2, "java", "x", null);
        ctx.getBean(TaskMapper.class).enqueue(id);
        long taskId = db.queryForObject("SELECT id FROM judge_tasks WHERE submission_id=?", Long.class, id);
        ctx.getBean(TaskRecoveryService.class).claim(taskId, "node", 45);
        assertThat(subs.markRunning(id, 1)).isOne();
        var row = subs.find(id).orElseThrow();
        for (String target : new String[]{"INSERT ON outbox", "UPDATE ON judge_tasks"}) {
            db.execute("CREATE TRIGGER fail_write BEFORE " + target
                    + " FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected failure'");
            try {
                assertThatThrownBy(() -> results.finishClaim(row, "AC", 100, null, 1, 1))
                        .isInstanceOf(DataAccessException.class).hasMessageContaining("injected failure");
            } finally {
                db.execute("DROP TRIGGER fail_write");
            }
            assertThat(subs.statusOf(id)).isEqualTo("RUNNING");
            assertThat(db.queryForObject("SELECT status FROM judge_tasks WHERE id=?", String.class, taskId))
                    .isEqualTo("ASSIGNED");
            assertThat(count("SELECT accepted FROM problem_stats WHERE problem_id=2")).isZero();
            assertThat(count("SELECT COUNT(*) FROM outbox WHERE event_key='verdict:" + id + "'")).isZero();
        }
        assertThat(results.finishClaim(row, "AC", 100, null, 1, 1)).isTrue();
        assertThat(results.finishClaim(row, "AC", 100, null, 1, 1)).isFalse();
        assertThat(count("SELECT accepted FROM problem_stats WHERE problem_id=2")).isOne();
        assertThat(count("SELECT COUNT(*) FROM outbox WHERE event_key='verdict:" + id + "'")).isOne();
    }

    @Test
    void concurrentEditDoesNotChangeVersionInsideSubmissionSnapshot() throws Exception {
        var subs = ctx.getBean(SubmissionMapper.class);
        var versions = ctx.getBean(ProblemVersionMapper.class);
        var service = ctx.getBean(ProblemVersionService.class);
        var pool = Executors.newSingleThreadExecutor();
        try {
            tx.executeWithoutResult(ignored -> {
                long before = subs.currentVersion(2);
                var edit = pool.submit(() -> tx.executeWithoutResult(s ->
                        service.revise(2, () -> db.update("UPDATE problems SET title='New' WHERE id=2"))));
                try {
                    edit.get(10, TimeUnit.SECONDS);
                } catch (Exception ex) {
                    throw new AssertionError(ex);
                }
                long id = subs.insert(1, 2, "python", "x", null);
                assertThat(versions.submissionVersion(id)).isEqualTo(before);
                assertThat(subs.find(id).orElseThrow().problemTitle()).isNotEqualTo("New");
            });
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void editsSerializeAndQueuedSubmissionKeepsItsVersion() throws Exception {
        var service = ctx.getBean(ProblemVersionService.class);
        var versions = ctx.getBean(ProblemVersionMapper.class);
        var subs = ctx.getBean(SubmissionMapper.class);
        long id = subs.insert(1, 1, "java", "x", null);
        long original = versions.submissionVersion(id);
        var cases = versions.judgeCases(original);
        var title = subs.find(id).orElseThrow().problemTitle();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> tx.executeWithoutResult(s -> service.revise(1, () ->
                    db.update("UPDATE problems SET time_limit_ms=99, title='Edited' WHERE id=1"))));
            var b = pool.submit(() -> tx.executeWithoutResult(s -> service.revise(1, () ->
                    db.update("UPDATE test_cases SET expected_output='new' WHERE problem_id=1"))));
            a.get(15, TimeUnit.SECONDS);
            b.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT current_version FROM problems WHERE id=1")).isEqualTo(3);
        assertThat(subs.find(id).orElseThrow().problemTitle()).isEqualTo(title);
        assertThat(versions.judgeCases(versions.submissionVersion(id))).isEqualTo(cases);
        long next = subs.insert(1, 1, "java", "x", null);
        assertThat(versions.judgeCases(versions.submissionVersion(next))).isNotEmpty().allSatisfy(c -> {
            assertThat(c.timeLimitMs()).isEqualTo(99);
            assertThat(c.expectedOutput()).isEqualTo("new");
        });
    }

    private long count(String query) {
        return db.queryForObject(query, Long.class);
    }
}
