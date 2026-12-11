package com.judgex.service;

import com.judgex.repo.SubmissionMapper;
import com.judgex.repo.TaskMapper;
import com.judgex.web.dto.Dto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskRecoveryServiceTest {

    private static final long TASK_ID = 11L;
    private static final long SUBMISSION_ID = 22L;
    private static final String WORKER = "node-a";
    private static final int ATTEMPT = 1;
    private static final TaskMapper.Lease LEASE =
            new TaskMapper.Lease(TASK_ID, SUBMISSION_ID, WORKER, ATTEMPT);

    private final TaskMapper tasks = mock(TaskMapper.class);
    private final SubmissionMapper submissions = mock(SubmissionMapper.class);
    private final ResultService results = mock(ResultService.class);
    private final TaskRecoveryService service = new TaskRecoveryService(tasks, submissions, results);

    @Test
    void renewedLeaseDoesNotTouchSubmission() {
        when(tasks.lockExpired(eq(LEASE), any())).thenReturn(null);
        assertThat(service.recover(LEASE)).isEqualTo(TaskRecoveryService.Outcome.STALE);
        verify(submissions, never()).resetForRetry(SUBMISSION_ID, ATTEMPT);
    }

    @Test
    @DisplayName("当前 attempt 可重置提交并原子地放回队列")
    void currentAttemptIsRequeued() {
        when(tasks.lockExpired(eq(LEASE), any())).thenReturn(TASK_ID);
        when(submissions.resetForRetry(SUBMISSION_ID, ATTEMPT)).thenReturn(true);
        when(tasks.requeue(TASK_ID, WORKER, ATTEMPT)).thenReturn(true);

        assertThat(service.recover(LEASE)).isEqualTo(TaskRecoveryService.Outcome.REQUEUED);
    }

    @Test
    @DisplayName("旧 attempt 已失去提交所有权时不再排队")
    void staleAttemptIsIgnored() {
        when(tasks.lockExpired(eq(LEASE), any())).thenReturn(TASK_ID);
        when(submissions.resetForRetry(SUBMISSION_ID, ATTEMPT)).thenReturn(false);
        when(submissions.statusOf(SUBMISSION_ID)).thenReturn("RUNNING");

        assertThat(service.recover(LEASE)).isEqualTo(TaskRecoveryService.Outcome.STALE);
        verify(tasks, never()).requeue(TASK_ID, WORKER, ATTEMPT);
    }

    @Test
    @DisplayName("提交已完成后只收尾任务，不把终态重置为 QUEUED")
    void completedSubmissionOnlyFinishesTask() {
        when(tasks.lockExpired(eq(LEASE), any())).thenReturn(TASK_ID);
        when(submissions.resetForRetry(SUBMISSION_ID, ATTEMPT)).thenReturn(false);
        when(submissions.statusOf(SUBMISSION_ID)).thenReturn("DONE");

        assertThat(service.recover(LEASE)).isEqualTo(TaskRecoveryService.Outcome.ALREADY_DONE);
        verify(tasks).complete(TASK_ID, WORKER, ATTEMPT);
        verify(tasks, never()).requeue(TASK_ID, WORKER, ATTEMPT);
    }

    @Test
    @DisplayName("达到重试上限时提交 SYSTEM_ERROR 并把任务置为 DEAD")
    void exhaustedAttemptBecomesDead() {
        TaskMapper.Lease exhausted =
                new TaskMapper.Lease(TASK_ID, SUBMISSION_ID, WORKER, TaskRecoveryService.MAX_ATTEMPTS);
        Dto.SubmissionRow row = new Dto.SubmissionRow(
                SUBMISSION_ID, 7L, "Alice", 3L, "A+B", "a-plus-b",
                "java", "RUNNING", null, 0, 0, 0, 0,
                "2026-11-28T12:00:00", null);
        when(tasks.lockExpired(eq(exhausted), any())).thenReturn(TASK_ID);
        when(submissions.find(SUBMISSION_ID)).thenReturn(Optional.of(row));
        when(results.finishAndPublish(
                row, "SYSTEM_ERROR", 0, "judge node lost after 3 attempts", 0L,
                TaskRecoveryService.MAX_ATTEMPTS)).thenReturn(true);
        when(tasks.deadLetter(
                TASK_ID, WORKER, TaskRecoveryService.MAX_ATTEMPTS,
                "lease expired after 3 attempts")).thenReturn(true);

        assertThat(service.recover(exhausted)).isEqualTo(TaskRecoveryService.Outcome.DEAD);
    }
}
