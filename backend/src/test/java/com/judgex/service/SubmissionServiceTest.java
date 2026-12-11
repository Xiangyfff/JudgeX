package com.judgex.service;

import com.judgex.auth.UserPrincipal;
import com.judgex.common.ApiException;
import com.judgex.config.JudgexProps;
import com.judgex.mq.TaskDispatch;
import com.judgex.repo.ProblemMapper;
import com.judgex.repo.ProblemStatsMapper;
import com.judgex.repo.SubmissionMapper;
import com.judgex.repo.TaskMapper;
import com.judgex.repo.UserMapper;
import com.judgex.redis.TokenBucketLimiter;
import com.judgex.sandbox.LanguageRegistry;
import com.judgex.web.dto.Dto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SubmissionServiceTest {

    private static final long USER_ID = 7L;
    private static final long PROBLEM_ID = 3L;
    private static final long SUBMISSION_ID = 99L;

    private final SubmissionMapper submissions = mock(SubmissionMapper.class);
    private final ProblemMapper problems = mock(ProblemMapper.class);
    private final TaskMapper tasks = mock(TaskMapper.class);
    private final UserMapper users = mock(UserMapper.class);
    private final LanguageRegistry languages = mock(LanguageRegistry.class);
    private final ProgressHub hub = mock(ProgressHub.class);
    private final TokenBucketLimiter limiter = mock(TokenBucketLimiter.class);
    private final TaskDispatch dispatch = mock(TaskDispatch.class);
    private final ProblemStatsMapper stats = mock(ProblemStatsMapper.class);

    private final UserPrincipal user = new UserPrincipal(USER_ID, "alice", "Alice", "USER");
    private final Dto.CreateSubmissionRequest request =
            new Dto.CreateSubmissionRequest(PROBLEM_ID, "java", "class Main {}");
    private final Dto.ProblemSummary problem = new Dto.ProblemSummary(
            PROBLEM_ID, "a-plus-b", "A+B", "EASY", "",
            1000, 256, true, "STDIN", null, 0, 0, 0);
    private final Dto.SubmissionRow row = new Dto.SubmissionRow(
            SUBMISSION_ID, USER_ID, "Alice", PROBLEM_ID, "A+B", "a-plus-b",
            "java", "QUEUED", null, 0, 0, 0, 0,
            "2026-11-28T12:00:00", null);

    private SubmissionService service;

    @BeforeEach
    void setUp() {
        JudgexProps props = mock(JudgexProps.class);
        when(props.limits()).thenReturn(new JudgexProps.Limits(65536, 1, 20));
        service = new SubmissionService(submissions, problems, tasks, users, languages, props,
                hub, limiter, dispatch, stats);
        when(languages.supports("java")).thenReturn(true);
    }

    @Test
    @DisplayName("幂等重放返回已有提交，不消耗限流令牌也不重复入队")
    void replayReturnsExistingSubmissionWithoutNewSideEffects() {
        when(submissions.findIdByIdem(USER_ID, "same-key")).thenReturn(Optional.of(SUBMISSION_ID));
        when(submissions.find(SUBMISSION_ID)).thenReturn(Optional.of(row));

        Dto.SubmissionRow result = service.create(user, request, "same-key");

        assertThat(result).isSameAs(row);
        verify(users).lock(USER_ID);
        verify(limiter, never()).acquire(anyLong(), eq(20));
        verify(submissions, never()).insert(anyLong(), anyLong(), anyString(), anyString(), anyString());
        verify(tasks, never()).enqueue(anyLong());
        verify(stats, never()).incrementSubmissions(anyLong());
    }

    @Test
    void studentCannotSubmitToUnpublishedProblem() {
        var draft = new Dto.ProblemSummary(PROBLEM_ID, "draft", "Draft", "EASY", "",
                1000, 256, false, "STDIN", null, 0, 0, 0);
        when(problems.find(PROBLEM_ID)).thenReturn(Optional.of(draft));

        assertThatThrownBy(() -> service.create(user, request, null))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(limiter, never()).acquire(anyLong(), eq(20));
        verify(tasks, never()).enqueue(anyLong());
    }

    @Test
    @DisplayName("创建提交时先锁用户，再做活跃数和插入，避免两个请求同时通过")
    void userLockSerializesActiveSubmissionCheckAndInsert() {
        when(problems.find(PROBLEM_ID)).thenReturn(Optional.of(problem));
        when(submissions.activeCount(USER_ID)).thenReturn(0);
        when(submissions.insert(eq(USER_ID), eq(PROBLEM_ID), eq("java"), anyString(), any()))
                .thenReturn(SUBMISSION_ID);
        when(submissions.find(SUBMISSION_ID)).thenReturn(Optional.of(row));

        Dto.SubmissionRow result = service.create(
                user, request, "new-key");

        assertThat(result).isSameAs(row);
        InOrder order = inOrder(users, submissions, stats, tasks);
        order.verify(users).lock(USER_ID);
        order.verify(submissions).activeCount(USER_ID);
        order.verify(submissions).insert(eq(USER_ID), eq(PROBLEM_ID), eq("java"), anyString(), any());
        // The counter is written in the same transaction, before the task is enqueued.
        order.verify(stats).incrementSubmissions(PROBLEM_ID);
        order.verify(tasks).enqueue(SUBMISSION_ID);
    }
}
