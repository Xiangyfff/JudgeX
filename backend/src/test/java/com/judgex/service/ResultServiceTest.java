package com.judgex.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.judgex.config.JudgexProps;
import com.judgex.mq.OutboxMapper;
import com.judgex.repo.ProblemStatsMapper;
import com.judgex.repo.SubmissionMapper;
import com.judgex.web.dto.Dto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ResultServiceTest {

    private static final long SUBMISSION_ID = 42L;
    private static final long PROBLEM_ID = 3L;
    private static final Dto.SubmissionRow ROW = new Dto.SubmissionRow(
            SUBMISSION_ID, 7L, "Alice", PROBLEM_ID, "A+B", "a-plus-b",
            "java", "RUNNING", null, 0, 0, 0, 0,
            "2026-11-28T12:00:00", null);

    private final SubmissionMapper submissions = mock(SubmissionMapper.class);
    private final OutboxMapper outbox = mock(OutboxMapper.class, CALLS_REAL_METHODS);
    private final ProblemStatsMapper stats = mock(ProblemStatsMapper.class);

    @Test
    @DisplayName("outbox 写库失败向上抛出，让结果更新和事件在同一事务中回滚")
    void outboxFailureIsNotSwallowed() {
        when(submissions.finish(SUBMISSION_ID, 1, "DONE", "AC", 100, null, 50L)).thenReturn(1);
        doThrow(new IllegalStateException("outbox unavailable"))
                .when(outbox).insertEvent(anyString(), anyString(), anyString(), any(LocalDateTime.class));

        ResultService service = service(propsWithMq(true));

        assertThatThrownBy(() -> service.finishAndPublish(ROW, "AC", 100, null, 50L, 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("outbox unavailable");
    }

    @Test
    @DisplayName("AC 终态写成功后，接受数在同一事务里加一")
    void acceptedCounterIncrementsOnceForAc() {
        when(submissions.finish(eq(SUBMISSION_ID), anyInt(), anyString(), anyString(), anyInt(),
                any(), anyLong())).thenReturn(1);
        ResultService service = service(propsWithMq(true));

        assertThat(service.finishAndPublish(ROW, "AC", 100, null, 50L, 1)).isTrue();

        verify(stats).incrementAccepted(PROBLEM_ID);
        verify(stats, never()).incrementSubmissions(anyLong());
    }

    @Test
    @DisplayName("非 AC 终态不增加接受数")
    void nonAcVerdictDoesNotCountAsAccepted() {
        when(submissions.finish(eq(SUBMISSION_ID), anyInt(), anyString(), anyString(), anyInt(),
                any(), anyLong())).thenReturn(1);
        ResultService service = service(propsWithMq(true));

        assertThat(service.finishAndPublish(ROW, "WA", 20, null, 50L, 1)).isTrue();

        verify(stats, never()).incrementAccepted(anyLong());
    }

    @Test
    @DisplayName("旧 attempt 或已终态写不进去时，不能重复记一次 AC")
    void lateOrDuplicateVerdictDoesNotCount() {
        when(submissions.finish(eq(SUBMISSION_ID), anyInt(), anyString(), anyString(), anyInt(),
                any(), anyLong())).thenReturn(0);
        ResultService service = service(propsWithMq(true));

        assertThat(service.finishAndPublish(ROW, "AC", 100, null, 50L, 1)).isFalse();

        verifyNoInteractions(stats);
        verify(outbox, never()).insertEvent(anyString(), anyString(), anyString(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("MQ 关闭时仍要记 AC，只是不写发件箱")
    void acceptedCounterWorksWithoutMq() {
        when(submissions.finish(eq(SUBMISSION_ID), anyInt(), anyString(), anyString(), anyInt(),
                any(), anyLong())).thenReturn(1);
        ResultService service = service(propsWithMq(false));

        assertThat(service.finishAndPublish(ROW, "AC", 100, null, 50L, 1)).isTrue();

        verify(stats).incrementAccepted(PROBLEM_ID);
        verify(outbox, never()).insertEvent(anyString(), anyString(), anyString(), any(LocalDateTime.class));
    }

    private ResultService service(JudgexProps props) {
        return new ResultService(submissions, outbox, new ObjectMapper(), props, stats, mock(com.judgex.repo.TaskMapper.class));
    }

    private static JudgexProps propsWithMq(boolean enabled) {
        JudgexProps.Mq mq = new JudgexProps.Mq(
                enabled, "127.0.0.1:9876", "judgex-result", "judgex-task", "judgex-lease",
                "producer", "notify", "dispatch", "lease", 4, 6);
        return new JudgexProps("secret", 1, null, null, null, null, mq, null);
    }
}
