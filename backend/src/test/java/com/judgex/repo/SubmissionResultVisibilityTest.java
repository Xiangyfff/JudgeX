package com.judgex.repo;

import com.judgex.config.MyBatisConfig;
import com.judgex.web.dto.Dto;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class SubmissionResultVisibilityTest {

    @Test
    void returnsOutputOnlyForPublicCases() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:submission-results;DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE submissions (id BIGINT PRIMARY KEY, problem_version_id BIGINT)");
        jdbc.update("INSERT INTO submissions VALUES (1, 11), (2, 12)");
        jdbc.execute("CREATE TABLE problem_version_cases (version_id BIGINT, case_id BIGINT, hidden INT)");
        jdbc.execute("""
                CREATE TABLE test_results (
                    submission_id BIGINT, case_id BIGINT, ordinal INT, verdict VARCHAR(32),
                    time_ms INT, memory_kb INT, stdout VARCHAR(255), stderr VARCHAR(255), points INT
                )
                """);
        jdbc.update("INSERT INTO problem_version_cases VALUES (11,10,0), (11,20,1), (12,20,0)");
        jdbc.update("""
                INSERT INTO test_results VALUES
                    (1, 10, 1, 'WA', 3, 0, 'public out', 'public err', 0),
                    (1, 20, 2, 'WA', 3, 0, 'hidden out', 'hidden err', 0),
                    (1, 30, 3, 'AC', 3, 0, 'old out', 'old err', 10),
                    (2, 10, 1, 'AC', 3, 0, 'other submission', '', 10)
                """);

        List<Dto.TestResultRow> results;
        try (var session = new MyBatisConfig().sqlSessionFactory(dataSource).openSession()) {
            results = session.getMapper(SubmissionMapper.class).results(1);
        }

        assertThat(results).extracting(Dto.TestResultRow::ordinal, Dto.TestResultRow::verdict,
                        Dto.TestResultRow::stdout, Dto.TestResultRow::stderr)
                .containsExactly(tuple(1, "WA", "public out", "public err"),
                        tuple(2, "WA", "", ""), tuple(3, "AC", "", ""));
    }
}
