package com.judgex.service;

import com.judgex.repo.SubmissionMapper;
import com.judgex.repo.TaskMapper;
import com.judgex.web.dto.Dto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Keeps initial claim and expired-lease recovery in short, separate transactions.
 *
 * <p>Recovery locks the matching expired task row before it resets the submission while it still belongs to the expired attempt, then
 * requeues the task with the same attempt token. If either update loses to a late worker, the
 * whole transaction rolls back instead of leaving a QUEUED task attached to a DONE submission.
 */
@Service
public class TaskRecoveryService {

    public static final int MAX_ATTEMPTS = 3;

    public enum Outcome {
        REQUEUED,
        DEAD,
        ALREADY_DONE,
        STALE
    }

    private final TaskMapper tasks;
    private final SubmissionMapper submissions;
    private final ResultService results;

    public TaskRecoveryService(TaskMapper tasks, SubmissionMapper submissions, ResultService results) {
        this.tasks = tasks;
        this.submissions = submissions;
        this.results = results;
    }

    // Read the fencing token under the same lock as the winning update. A paused
    // claimant must not resume later and accidentally pick up another worker's token.
    @Transactional
    public TaskMapper.ClaimedTask claim(long taskId, String workerId, long leaseSeconds) {
        return tasks.tryClaim(taskId, workerId, leaseSeconds) ? tasks.claimed(taskId) : null;
    }

    @Transactional
    public Outcome recover(TaskMapper.Lease lease) {
        if (tasks.lockExpired(lease, LocalDateTime.now()) == null) {
            return Outcome.STALE;
        }
        if (lease.attempts() >= MAX_ATTEMPTS) {
            return exhaust(lease);
        }

        if (submissions.resetForRetry(lease.submissionId(), lease.attempts())) {
            if (!tasks.requeue(lease.taskId(), lease.workerId(), lease.attempts())) {
                throw new IllegalStateException("task " + lease.taskId()
                        + " changed while its expired submission was being reset");
            }
            return Outcome.REQUEUED;
        }

        if ("DONE".equals(submissions.statusOf(lease.submissionId()))) {
            tasks.complete(lease.taskId(), lease.workerId(), lease.attempts());
            return Outcome.ALREADY_DONE;
        }
        return Outcome.STALE;
    }

    private Outcome exhaust(TaskMapper.Lease lease) {
        Dto.SubmissionRow row = submissions.find(lease.submissionId()).orElse(null);
        if (row == null) {
            return Outcome.STALE;
        }
        if ("QUEUED".equals(row.status())) {
            submissions.markRunning(lease.submissionId(), lease.attempts());
        }
        boolean finished = results.finishAndPublish(
                row,
                "SYSTEM_ERROR",
                0,
                "judge node lost after " + lease.attempts() + " attempts",
                0,
                lease.attempts());
        if (!finished) {
            if ("DONE".equals(submissions.statusOf(lease.submissionId())) || "DONE".equals(row.status())) {
                tasks.complete(lease.taskId(), lease.workerId(), lease.attempts());
                return Outcome.ALREADY_DONE;
            }
            return Outcome.STALE;
        }
        if (!tasks.deadLetter(lease.taskId(), lease.workerId(), lease.attempts(),
                "lease expired after " + lease.attempts() + " attempts")) {
            throw new IllegalStateException("task " + lease.taskId()
                    + " lost its claim while being dead-lettered");
        }
        return Outcome.DEAD;
    }
}
