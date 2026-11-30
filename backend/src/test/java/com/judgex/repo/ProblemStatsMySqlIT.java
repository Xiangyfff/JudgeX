package com.judgex.repo;

import com.judgex.config.MyBatisConfig;
import com.judgex.web.dto.Dto;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-MySQL test for problem_stats: the V4 backfill, the counter writes that ride along
 * with submission/verdict transactions, and the list query that reads them.
 *
 * <p>Named *IT so the hermetic surefire run never touches a database. Run it with
 * {@code mvn -o test -Dtest=ProblemStatsMySqlIT}.
 */
class ProblemStatsMySqlIT {

    private static final String HOST = "127.0.0.1:3306";
    private static final String PARAMS =
            "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                    + "&useSSL=false&allowPublicKeyRetrieval=true";
    private static final String ADMIN_URL = "jdbc:mysql://" + HOST + "/" + PARAMS;
    private static final String TEST_DB = "judgex_stats_test";
    private static final String TEST_URL = "jdbc:mysql://" + HOST + "/" + TEST_DB + PARAMS;
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    private static DriverManagerDataSource dataSource;
    private static SqlSessionFactory factory;
    private static long backfillUserId;
    private static long backfillProblemId;
    private static long emptyProblemId;

    @BeforeAll
    static void migrateToV3ThenBackfillWithV4() throws Exception {
        try (Connection admin = adminConnection(); Statement st = admin.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + TEST_DB);
            st.execute("CREATE DATABASE " + TEST_DB
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }

        dataSource = new DriverManagerDataSource(TEST_URL, "root", "123456");
        factory = new MyBatisConfig().sqlSessionFactory(dataSource);

        try (Connection c = dataSource.getConnection()) {
            // The interesting part: rows exist before V4 runs, so the backfill has real work.
            executeMigration(c, "/db/migration/V1__init.sql");
            executeMigration(c, "/db/migration/V2__function_mode.sql");
            executeMigration(c, "/db/migration/V3__judge_attempt_fencing.sql");

            backfillUserId = insertAndReturnKey(c,
                    "INSERT INTO users (username, password_hash, display_name, role)"
                            + " VALUES ('stats_user', 'x', 'Stats User', 'USER')");
            backfillProblemId = insertAndReturnKey(c,
                    "INSERT INTO problems (slug, title, difficulty, statement)"
                            + " VALUES ('stats-a', 'Stats A', 'EASY', '')");
            emptyProblemId = insertAndReturnKey(c,
                    "INSERT INTO problems (slug, title, difficulty, statement)"
                            + " VALUES ('stats-b', 'Stats B', 'EASY', '')");
            // Two terminal submissions (one AC, one WA) and one still queued.
            insertSubmission(c, backfillProblemId, "AC", "DONE");
            insertSubmission(c, backfillProblemId, "WA", "DONE");
            insertSubmission(c, backfillProblemId, null, "QUEUED");

            executeMigration(c, "/db/migration/V4__problem_stats.sql");
        }
    }

    @AfterAll
    static void dropDatabase() {
        try (Connection admin = adminConnection(); Statement st = admin.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + TEST_DB);
        } catch (SQLException ignored) {
            // best-effort cleanup
        }
    }

    @Test
    @DisplayName("V4 回填：已有提交数全部计入，只把 AC 计入接受数")
    void backfillCountsExistingSubmissions() throws SQLException {
        assertThat(statsOf(backfillProblemId)).containsExactly(3L, 1L);
        assertThat(statsOf(emptyProblemId)).containsExactly(0L, 0L);
    }

    @Test
    @DisplayName("新提交 +1，AC 终态再 +1；重复 finish 不再加 AC")
    void createAndAcFlowIncrementsExactlyOnce() throws SQLException {
        long problemId = newProblem();
        long submissionId = insertSubmission(problemId, null, "QUEUED");

        try (SqlSession session = factory.openSession(true)) {
            SubmissionMapper submissions = session.getMapper(SubmissionMapper.class);
            ProblemStatsMapper stats = session.getMapper(ProblemStatsMapper.class);

            stats.incrementSubmissions(problemId);
            assertThat(statsOf(problemId)).containsExactly(1L, 0L);

            LocalDateTime now = LocalDateTime.now();
            assertThat(submissions.markRunning(submissionId, 1)).isEqualTo(1);
            assertThat(submissions.finishRow(submissionId, 1, "DONE", "AC", 100, null, 42L, now))
                    .isEqualTo(1);
            stats.incrementAccepted(problemId);
            assertThat(statsOf(problemId)).containsExactly(1L, 1L);

            // A reclaimed lease replaying the same verdict writes nothing, so it must not count.
            assertThat(submissions.finishRow(submissionId, 1, "DONE", "AC", 100, null, 42L, now))
                    .isEqualTo(0);
            assertThat(statsOf(problemId)).containsExactly(1L, 1L);
        }
    }

    @Test
    @DisplayName("非 AC 只加提交数，不加接受数")
    void nonAcOnlyCountsSubmission() throws SQLException {
        long problemId = newProblem();
        long submissionId = insertSubmission(problemId, null, "QUEUED");

        try (SqlSession session = factory.openSession(true)) {
            SubmissionMapper submissions = session.getMapper(SubmissionMapper.class);
            session.getMapper(ProblemStatsMapper.class).incrementSubmissions(problemId);
            LocalDateTime now = LocalDateTime.now();
            submissions.markRunning(submissionId, 1);
            assertThat(submissions.finishRow(submissionId, 1, "DONE", "WA", 20, null, 42L, now))
                    .isEqualTo(1);

            assertThat(statsOf(problemId)).containsExactly(1L, 0L);
        }
    }

    @Test
    @DisplayName("题库列表读的是统计表，且与原实时聚合结果一致")
    void summariesAgreeWithStats() throws SQLException {
        try (SqlSession session = factory.openSession(true)) {
            List<Dto.ProblemSummary> rows = session.getMapper(ProblemMapper.class).summaries(true);
            Optional<Dto.ProblemSummary> a = rows.stream()
                    .filter(r -> r.id() == backfillProblemId).findFirst();
            Optional<Dto.ProblemSummary> b = rows.stream()
                    .filter(r -> r.id() == emptyProblemId).findFirst();

            assertThat(a).isPresent();
            assertThat(a.get().submissions()).isEqualTo(3);
            assertThat(a.get().accepted()).isEqualTo(1);
            assertThat(a.get().acceptRate()).isEqualTo(33.3);

            assertThat(b).isPresent();
            assertThat(b.get().submissions()).isZero();
            assertThat(b.get().accepted()).isZero();
            assertThat(b.get().acceptRate()).isZero();

            assertThat(liveAggregate(backfillProblemId)).containsExactly(3L, 1L);
        }
    }

    @Test
    @DisplayName("删题目时外键级联带走统计行")
    void deletingProblemCascadesStats() throws SQLException {
        long problemId = newProblem();
        try (SqlSession session = factory.openSession(true)) {
            session.getMapper(ProblemStatsMapper.class).ensure(problemId);
            assertThat(statsOf(problemId)).containsExactly(0L, 0L);
            session.getMapper(ProblemMapper.class).delete(problemId);
        }
        assertThat(statsRowExists(problemId)).isFalse();
    }

    @Test
    @DisplayName("没有统计行的老题目仍然显示 0，不会被列表隐藏")
    void problemWithoutStatsRowStillListed() throws SQLException {
        long problemId = newProblem();
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.executeUpdate("DELETE FROM problem_stats WHERE problem_id = " + problemId);
        }
        try (SqlSession session = factory.openSession(true)) {
            List<Dto.ProblemSummary> rows = session.getMapper(ProblemMapper.class).summaries(true);
            Dto.ProblemSummary row = rows.stream().filter(r -> r.id() == problemId).findFirst().orElseThrow();
            assertThat(row.submissions()).isZero();
            assertThat(row.accepted()).isZero();
            assertThat(row.acceptRate()).isZero();
        }
    }

    // ---------------------------------------------------------------- fixtures

    private static long newProblem() {
        try (Connection c = dataSource.getConnection()) {
            String slug = "stats_" + SEQUENCE.incrementAndGet();
            return insertAndReturnKey(c,
                    "INSERT INTO problems (slug, title, difficulty, statement)"
                            + " VALUES ('" + slug + "', 'Stats " + slug + "', 'EASY', '')");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long insertSubmission(Connection c, long problemId, String verdict, String status)
            throws SQLException {
        return insertAndReturnKey(c,
                "INSERT INTO submissions (user_id, problem_id, language, source_code, status, verdict)"
                        + " VALUES (" + backfillUserId + ", " + problemId + ", 'python', 'print(1)', '"
                        + status + "', " + (verdict == null ? "NULL" : "'" + verdict + "'") + ")");
    }

    private static long insertSubmission(long problemId, String verdict, String status) {
        try (Connection c = dataSource.getConnection()) {
            return insertSubmission(c, problemId, verdict, status);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Long> statsOf(long problemId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT submissions, accepted FROM problem_stats WHERE problem_id = ?")) {
            ps.setLong(1, problemId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return List.of();
                }
                return List.of(rs.getLong(1), rs.getLong(2));
            }
        }
    }

    private static boolean statsRowExists(long problemId) throws SQLException {
        return !statsOf(problemId).isEmpty();
    }

    private static List<Long> liveAggregate(long problemId) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*), SUM(verdict = 'AC') FROM submissions WHERE problem_id = ?")) {
            ps.setLong(1, problemId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return List.of(rs.getLong(1), rs.getLong(2));
            }
        }
    }

    private static Connection adminConnection() throws SQLException {
        try {
            return DriverManager.getConnection(ADMIN_URL, "root", "123456");
        } catch (SQLException rootFailed) {
            return DriverManager.getConnection(ADMIN_URL, "judgex", "judgex");
        }
    }

    private static void executeMigration(Connection c, String resource) throws Exception {
        String sql;
        try (InputStream in = ProblemStatsMySqlIT.class.getResourceAsStream(resource)) {
            assertThat(in).as(resource + " on test classpath").isNotNull();
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (sql.startsWith("\uFEFF")) {
            sql = sql.substring(1);
        }
        StringBuilder ddl = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                ddl.append(line).append('\n');
            }
        }
        for (String statement : ddl.toString().split(";")) {
            if (!statement.isBlank()) {
                try (Statement st = c.createStatement()) {
                    st.execute(statement);
                }
            }
        }
    }

    private static long insertAndReturnKey(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = st.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
