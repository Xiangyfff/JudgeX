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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

import java.util.List;

@Service
public class SubmissionService {

    private static final Logger log = LoggerFactory.getLogger(SubmissionService.class);

    private final SubmissionMapper submissions;
    private final ProblemMapper problems;
    private final TaskMapper tasks;
    private final UserMapper users;
    private final LanguageRegistry languages;
    private final JudgexProps props;
    private final ProgressHub hub;
    private final TokenBucketLimiter limiter;
    private final TaskDispatch dispatch;
    private final ProblemStatsMapper stats;

    public SubmissionService(SubmissionMapper submissions, ProblemMapper problems, TaskMapper tasks,
                             UserMapper users,
                             LanguageRegistry languages, JudgexProps props, ProgressHub hub,
                             TokenBucketLimiter limiter, TaskDispatch dispatch,
                             ProblemStatsMapper stats) {
        this.submissions = submissions;
        this.problems = problems;
        this.tasks = tasks;
        this.users = users;
        this.languages = languages;
        this.props = props;
        this.hub = hub;
        this.limiter = limiter;
        this.dispatch = dispatch;
        this.stats = stats;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Dto.SubmissionRow create(UserPrincipal user, Dto.CreateSubmissionRequest req, String idemKey) {
        if (req.problemId() == null) {
            throw ApiException.badRequest("problemId is required");
        }
        if (req.sourceCode() == null || req.sourceCode().isBlank()) {
            throw ApiException.badRequest("sourceCode is empty");
        }
        if (req.sourceCode().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > props.limits().maxSourceBytes()) {
            throw ApiException.badRequest("source exceeds " + props.limits().maxSourceBytes() + " bytes");
        }
        if (!languages.supports(req.language())) {
            throw ApiException.badRequest("language not available on this node: " + req.language());
        }
        // Serialize this user's create path. It makes both idempotency replay and the
        // "one active submission" check atomic across requests and application instances.
        // This must be the transaction's first read: a consistent read before the lock would
        // establish an old REPEATABLE READ snapshot and miss the request that just committed.
        users.lock(user.id());

        if (idemKey != null && !idemKey.isBlank()) {
            var existing = submissions.findIdByIdem(user.id(), idemKey);
            if (existing.isPresent()) {
                log.info("idempotent replay for user {} key {}", user.id(), idemKey);
                return submissions.find(existing.get()).orElseThrow();
            }
        }

        Dto.ProblemSummary problem = problems.find(req.problemId())
                .filter(p -> p.published() || user.isAdmin())
                .orElseThrow(() -> ApiException.notFound("problem"));

        enforceRate(user.id());
        if (submissions.activeCount(user.id()) >= props.limits().maxActivePerUser()) {
            throw ApiException.tooMany("you already have a submission in flight; wait for it to finish");
        }

        long id = submissions.insert(user.id(), problem.id(), req.language(), req.sourceCode(),
                idemKey == null || idemKey.isBlank() ? null : idemKey);
        // Same transaction as the submission row: counters can never see a row that was
        // rolled back, and a retried idempotent request returns before reaching this line.
        stats.incrementSubmissions(problem.id());
        tasks.enqueue(id);
        // Nudge the cluster: the row is committed with this transaction, so the ping goes out
        // after commit. A lost ping only costs one fallback poll — the task row is the truth.
        dispatch.taskQueued(id);
        Dto.SubmissionRow row = submissions.find(id).orElseThrow();
        hub.queuedAfterCommit(id);
        log.info("submission {} accepted for user {} problem {}", id, user.id(), problem.slug());
        return row;
    }

    private void enforceRate(long userId) {
        limiter.acquire(userId, props.limits().submitRatePerMinute());
    }

    /**
     * Source code and per-case output belong to the author. Everyone else, except an admin,
     * gets a 403 — the id is sequential, so "logged in" is not an authorisation.
     */
    public Dto.SubmissionRow authorize(long id, UserPrincipal viewer) {
        Dto.SubmissionRow row = submissions.find(id).orElseThrow(() -> ApiException.notFound("submission"));
        if (row.userId() != viewer.id() && !viewer.isAdmin()) {
            throw ApiException.forbidden("this submission belongs to another user");
        }
        return row;
    }

    @Transactional(readOnly = true)
    public Dto.SubmissionDetail detail(long id, UserPrincipal viewer) {
        var row = authorize(id, viewer);
        return new Dto.SubmissionDetail(row, submissions.source(id),
                submissions.compileOutput(id), submissions.results(id));
    }

    public List<Dto.SubmissionRow> list(Long userId, Long problemId, int limit) {
        return submissions.list(userId, problemId, Math.min(Math.max(limit, 1), 100));
    }
}
