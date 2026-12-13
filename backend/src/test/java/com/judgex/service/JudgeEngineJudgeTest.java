package com.judgex.service;

import com.judgex.config.JudgexProps;
import com.judgex.repo.ProblemMapper;
import com.judgex.repo.ProblemVersionMapper;
import com.judgex.repo.SubmissionMapper;
import com.judgex.redis.LeaderboardService;
import com.judgex.redis.ProblemCacheService;
import com.judgex.sandbox.ExecResult;
import com.judgex.sandbox.LanguageRegistry;
import com.judgex.sandbox.SandboxRunner;
import com.judgex.web.dto.Dto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Hermetic tests for the early exits of JudgeEngine.judge(): unsupported language,
 * compile infrastructure failure, compile error (CE) and replay suppression.
 * All collaborators are Mockito mocks; no Spring, database or sandbox process is started.
 */
class JudgeEngineJudgeTest {

    private static final long SUBMISSION_ID = 42L;
    private static final int ATTEMPT = 3;

    private final SubmissionMapper submissions = mock(SubmissionMapper.class);
    private final ProblemVersionMapper problems = mock(ProblemVersionMapper.class);
    private final LanguageRegistry languages = mock(LanguageRegistry.class);
    private final SandboxRunner sandbox = mock(SandboxRunner.class);
    private final ProgressHub hub = mock(ProgressHub.class);
    private final LeaderboardService leaderboard = mock(LeaderboardService.class);
    private final ResultService results = mock(ResultService.class);
    private final ProblemCacheService cache = mock(ProblemCacheService.class);

    @TempDir
    Path workDir;

    private JudgeEngine engine;
    private Dto.SubmissionRow row;

    @BeforeEach
    void setUp() {
        row = new Dto.SubmissionRow(SUBMISSION_ID, 7L, "alice", 3L, "Two Sum", "two-sum",
                "java", "QUEUED", null, 0, 0, 0, 0, "2026-01-01 00:00:00", null);
        JudgexProps props = new JudgexProps("test-secret", 1, null,
                new JudgexProps.Sandbox("local", 4096, workDir.toString(), "", "", "", 0, 0),
                null, null, null, null);
        engine = new JudgeEngine(submissions, problems, languages, sandbox, hub, props,
                leaderboard, results, cache);
        // The cache is transparent here: calling through it must reach the mapper stub.
        when(cache.judgeCases(anyLong(), any())).thenAnswer(call -> {
            Supplier<List<ProblemMapper.JudgeCase>> loader = call.getArgument(1);
            return loader.get();
        });

        when(submissions.find(SUBMISSION_ID)).thenReturn(Optional.of(row));
        when(submissions.markRunning(SUBMISSION_ID, ATTEMPT)).thenReturn(1);
        when(submissions.results(SUBMISSION_ID)).thenReturn(List.of());
        when(problems.submissionVersion(SUBMISSION_ID)).thenReturn(77L);
        when(problems.judgeCases(77L)).thenReturn(List.of(
                new ProblemMapper.JudgeCase(10L, 1, "", "", 100, 1000, 256, "STDIN", null)));
    }

    private static LanguageRegistry.Language javaLanguage() {
        return new LanguageRegistry.Language("java", "Java", "Main.java", "java",
                List.of("javac", "Main.java"), List.of("java", "Main"),
                null, null, "-Xmx%dm");
    }

    @Test
    @DisplayName("编译退出码非 0 -> CE，编译日志与编译耗时落库")
    void compileFailureProducesCe() {
        when(languages.get("java")).thenReturn(javaLanguage());
        when(submissions.source(SUBMISSION_ID)).thenReturn("class Main {}");
        when(sandbox.exec(anyList(), any(Path.class), anyString(), anyInt(), anyInt(), anyInt()))
                .thenReturn(new ExecResult(1, "", "Main.java:1: error: ';' expected",
                        12, 12, 0, false, false, null));
        String compileOutput = "Main.java:1: error: ';' expected";
        var done = new Dto.SubmissionRow(SUBMISSION_ID, row.userId(), row.user(), row.problemId(),
                row.problemTitle(), row.problemSlug(), row.language(), "DONE", "CE", 0, 12,
                0, 0, row.createdAt(), "2026-01-01 00:00:01");
        when(results.finishClaim(row, "CE", 0, compileOutput, 12L, ATTEMPT))
                .thenAnswer(call -> {
                    when(submissions.find(SUBMISSION_ID)).thenReturn(Optional.of(done));
                    return true;
                });

        engine.judge(SUBMISSION_ID, ATTEMPT);

        verify(results).finishClaim(row, "CE", 0, "Main.java:1: error: ';' expected", 12L, ATTEMPT);
        verify(hub).finish(done);
        verify(submissions, never()).addResult(anyLong(), anyInt(), anyLong(), anyInt(), anyString(),
                anyInt(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    @DisplayName("编译命令根本无法执行（error 非空）-> SYSTEM_ERROR")
    void compileInfrastructureFailureProducesSystemError() {
        when(languages.get("java")).thenReturn(javaLanguage());
        when(submissions.source(SUBMISSION_ID)).thenReturn("class Main {}");
        when(sandbox.exec(anyList(), any(Path.class), anyString(), anyInt(), anyInt(), anyInt()))
                .thenReturn(new ExecResult(-1, "", "", 0, -1, 0, false, false, "docker daemon down"));
        when(results.finishClaim(row, "SYSTEM_ERROR", 0, "", 0L, ATTEMPT)).thenReturn(true);

        engine.judge(SUBMISSION_ID, ATTEMPT);

        verify(results).finishClaim(row, "SYSTEM_ERROR", 0, "", 0L, ATTEMPT);
        verify(submissions, never()).addResult(anyLong(), anyInt(), anyLong(), anyInt(), anyString(),
                anyInt(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    void retriesUseDifferentWorkDirectories() {
        when(languages.get("java")).thenReturn(javaLanguage());
        when(submissions.source(SUBMISSION_ID)).thenReturn("class Main {}");
        when(submissions.markRunning(SUBMISSION_ID, ATTEMPT + 1)).thenReturn(1);
        Set<Path> paths = new HashSet<>();
        when(sandbox.exec(anyList(), any(Path.class), anyString(), anyInt(), anyInt(), anyInt()))
                .thenAnswer(call -> {
                    paths.add(call.getArgument(1));
                    return new ExecResult(1, "", "compile error", 12, 12, 0, false, false, null);
                });

        engine.judge(SUBMISSION_ID, ATTEMPT);
        engine.judge(SUBMISSION_ID, ATTEMPT + 1);

        assertThat(paths).hasSize(2).allSatisfy(dir -> assertThat(dir).doesNotExist());
    }

    @Test
    @DisplayName("节点不支持该语言 -> SYSTEM_ERROR，且不创建工目录、不跑沙箱")
    void unsupportedLanguageProducesSystemError() {
        when(languages.get("java")).thenReturn(null);
        when(results.finishClaim(row, "SYSTEM_ERROR", 0,
                "language not supported on this node: java", 0L, ATTEMPT)).thenReturn(true);

        engine.judge(SUBMISSION_ID, ATTEMPT);

        verify(results).finishClaim(row, "SYSTEM_ERROR", 0,
                "language not supported on this node: java", 0L, ATTEMPT);
        verifyNoInteractions(sandbox);
        verifyNoInteractions(problems);
    }

    @Test
    @DisplayName("submission 已是终态（markRunning 返回 0）时直接跳过，不编译不判题")
    void alreadyFinishedSubmissionIsSkipped() {
        when(submissions.markRunning(SUBMISSION_ID, ATTEMPT)).thenReturn(0);

        engine.judge(SUBMISSION_ID, ATTEMPT);

        verifyNoInteractions(languages);
        verifyNoInteractions(sandbox);
        verifyNoInteractions(results);
        verify(submissions, never()).source(SUBMISSION_ID);
    }
}
