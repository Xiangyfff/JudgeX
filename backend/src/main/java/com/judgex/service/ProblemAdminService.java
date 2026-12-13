package com.judgex.service;

import com.judgex.redis.ProblemCacheService;
import com.judgex.repo.ProblemMapper;
import com.judgex.repo.ProblemStatsMapper;
import com.judgex.web.dto.Dto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * Admin writes for problems and test cases.
 *
 * <p>Two things the controller used to do without: a transaction boundary, and cache
 * eviction ordered against the commit. Replacing test cases is delete-then-insert; without
 * a transaction a crash in between leaves the problem unjudgeable, and without afterCommit
 * a rolled-back edit could evict a cache that still matches the database.
 */
@Service
public class ProblemAdminService {

    private static final Logger log = LoggerFactory.getLogger(ProblemAdminService.class);

    private final ProblemVersionService versions;
    private final ProblemMapper problems;
    private final ProblemStatsMapper stats;
    private final ProblemCacheService cache;

    public ProblemAdminService(ProblemMapper problems, ProblemStatsMapper stats, ProblemCacheService cache,
                               ProblemVersionService versions) {
        this.versions = versions;
        this.problems = problems;
        this.stats = stats;
        this.cache = cache;
    }

    @Transactional
    public long create(Dto.ProblemUpsertRequest req) {
        long id = problems.insert(req);
        if (id > 0) {
            // A fresh problem has no submissions yet; the row keeps the list query uniform.
            stats.ensure(id);
            versions.revise(id, () -> {});
        }
        afterCommit(id);
        return id;
    }

    @Transactional
    public void update(long id, Dto.ProblemUpsertRequest req) {
        versions.revise(id, () -> problems.update(id, req));
        afterCommit(id);
    }

    @Transactional
    public void delete(long id) {
        // The stats row is removed by the foreign key cascade, entries by problem_id first.
        problems.delete(id);
        afterCommit(id);
    }

    @Transactional
    public void replaceCases(long id, List<Dto.TestCaseUpsertRequest> cases) {
        versions.revise(id, () -> problems.replaceCases(id, cases));
        afterCommit(id);
    }

    @Transactional
    public void addCase(long id, Dto.TestCaseUpsertRequest c) {
        versions.revise(id, () -> problems.insertCase(id, c));
        afterCommit(id);
    }

    /**
     * Evict after the commit, never before: if the transaction rolls back the database still
     * holds the old rows, and deleting the cache then would only cost a refill.
     */
    private void afterCommit(long problemId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidateSafely(problemId);
                }
            });
        } else {
            invalidateSafely(problemId);
        }
    }

    /**
     * Cache eviction must never fail an admin write. The TTL bounds how long a stale entry
     * can survive if this throws.
     */
    private void invalidateSafely(long problemId) {
        try {
            cache.invalidateProblem(problemId);
        } catch (RuntimeException e) {
            log.warn("cache invalidation failed for problem {}", problemId, e);
        }
    }
}
