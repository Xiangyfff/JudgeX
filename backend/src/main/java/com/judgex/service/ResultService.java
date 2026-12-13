package com.judgex.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.judgex.config.JudgexProps;
import com.judgex.mq.OutboxMapper;
import com.judgex.repo.ProblemStatsMapper;
import com.judgex.repo.SubmissionMapper;
import com.judgex.repo.TaskMapper;
import com.judgex.web.dto.Dto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Writes the verdict and the outbox row atomically.
 *
 * <p>This is the "transactional" half of the transactional-outbox pattern: either both the
 * submission reaches DONE and the event is queued, or neither happens. Delivery to the broker
 * is a separate, retryable step.
 */
@Service
public class ResultService {

    private static final Logger log = LoggerFactory.getLogger(ResultService.class);

    private final SubmissionMapper submissions;
    private final OutboxMapper outbox;
    private final ObjectMapper mapper;
    private final JudgexProps props;
    private final ProblemStatsMapper stats;
    private final TaskMapper tasks;

    public ResultService(SubmissionMapper submissions, OutboxMapper outbox, ObjectMapper mapper,
                         JudgexProps props, ProblemStatsMapper stats, TaskMapper tasks) {
        this.tasks = tasks;
        this.submissions = submissions;
        this.outbox = outbox;
        this.mapper = mapper;
        this.props = props;
        this.stats = stats;
    }

    @Transactional
    public boolean finishClaim(Dto.SubmissionRow row, String verdict, int score,
                               String compileOutput, long totalMs, int attempt) {
        String worker = props.worker().id();
        Long taskId = tasks.lockOwned(row.id(), worker, attempt, LocalDateTime.now());
        if (taskId == null) {
            return false;
        }
        if (!finishAndPublish(row, verdict, score, compileOutput, totalMs, attempt)
                || !tasks.complete(taskId, worker, attempt)) {
            throw new IllegalStateException("Inconsistent judge claim " + taskId + "/" + attempt);
        }
        return true;
    }

    // Called only after locking the task, including the expired-lease path to DEAD.
    @Transactional(propagation = Propagation.MANDATORY)
    boolean finishAndPublish(Dto.SubmissionRow row, String verdict, int score,
                                    String compileOutput, long totalMs, int attempt) {
        int written = submissions.finish(row.id(), attempt, "DONE", verdict, score,
                compileOutput, totalMs);
        if (written == 0) {
            // Already terminal or a newer attempt owns the run: never emit a second event.
            log.info("submission {} attempt {} cannot publish late verdict {}", row.id(), attempt, verdict);
            return false;
        }
        // Only the attempt that actually wrote the terminal row reaches this point, so a
        // reclaimed lease or a replayed verdict cannot count the same AC twice.
        if ("AC".equals(verdict)) {
            stats.incrementAccepted(row.problemId());
        }
        if (!props.mq().enabled()) {
            return true;
        }
        String payload;
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("submissionId", row.id());
            event.put("userId", row.userId());
            event.put("userName", row.user());
            event.put("problemId", row.problemId());
            event.put("problemTitle", row.problemTitle());
            event.put("language", row.language());
            event.put("verdict", verdict);
            event.put("score", score);
            event.put("totalMs", totalMs);
            event.put("at", Instant.now().toString());
            payload = mapper.writeValueAsString(event);
        } catch (IOException e) {
            throw new IllegalStateException("cannot serialise verdict event for " + row.id(), e);
        }
        // A database failure here must roll back the verdict update too. The outbox promise is
        // "verdict and event share a transaction", not "best effort after the verdict".
        outbox.append("verdict:" + row.id(), props.mq().topic(), payload);
        return true;
    }
}
