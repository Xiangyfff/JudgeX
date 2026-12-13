package com.judgex.redis;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.judgex.config.JudgexProps;
import com.judgex.repo.ProblemMapper;
import com.judgex.web.dto.Dto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Cache-aside for the two reads that dominate the hot paths: the problem list (every page
 * load) and the judge package (every submission). Both are pure derivations of MySQL, so
 * every failure mode here degrades to "ask the database" rather than to an error.
 *
 * <p>Two deliberate omissions:
 * <ul>
 *   <li>No invalidation on submits. Counters are read through a 5s TTL, and evicting the
 *       list on every submission would turn the cache into a write amplifier for no benefit.</li>
 *   <li>No distributed single-flight. Each JVM may rebuild a key once; that costs a handful
 *       of extra queries instead of a Redis lock with renewal and expiry edge cases.</li>
 * </ul>
 */
@Service
public class ProblemCacheService {

    private static final Logger log = LoggerFactory.getLogger(ProblemCacheService.class);

    private static final String LIST_PUBLIC = "problem:list:public";
    private static final String LIST_ADMIN = "problem:list:admin";
    private static final String PACKAGE_PREFIX = "problem:version:";

    private static final long DEFAULT_LIST_TTL_MS = 5_000;
    private static final long DEFAULT_LIST_JITTER_MS = 1_000;
    private static final long DEFAULT_PACKAGE_TTL_MS = 3_600_000;
    private static final long DEFAULT_PACKAGE_JITTER_MS = 300_000;
    private static final long MIN_TTL_MS = 1_000;
    /** A waiter never blocks longer than this on another request's database load. */
    private static final long WAIT_TIMEOUT_MS = 2_000;

    private static final TypeReference<List<Dto.ProblemSummary>> LIST_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<ProblemMapper.JudgeCase>> PACKAGE_TYPE = new TypeReference<>() {
    };

    private final RedisGate gate;
    private final ObjectMapper mapper;
    private final String keyPrefix;
    private final long listTtlMs;
    private final long listJitterMs;
    private final long packageTtlMs;
    private final long packageJitterMs;
    private final ConcurrentHashMap<String, CompletableFuture<Object>> inflight = new ConcurrentHashMap<>();

    public ProblemCacheService(RedisGate gate, ObjectMapper mapper, JudgexProps props) {
        this.gate = gate;
        this.mapper = mapper;
        this.keyPrefix = props.redis() == null || props.redis().keyPrefix() == null
                ? "jx:" : props.redis().keyPrefix();
        JudgexProps.Cache cache = props.cache();
        this.listTtlMs = validTtl(cache == null ? 0 : cache.problemListTtlMs(), DEFAULT_LIST_TTL_MS, "problem-list-ttl-ms");
        this.listJitterMs = validJitter(cache == null ? -1 : cache.problemListJitterMs(), DEFAULT_LIST_JITTER_MS, "problem-list-jitter-ms");
        this.packageTtlMs = validTtl(cache == null ? 0 : cache.judgePackageTtlMs(), DEFAULT_PACKAGE_TTL_MS, "judge-package-ttl-ms");
        this.packageJitterMs = validJitter(cache == null ? -1 : cache.judgePackageJitterMs(), DEFAULT_PACKAGE_JITTER_MS, "judge-package-jitter-ms");
    }

    /** Problem list snapshot; public and admin lists differ because unpublished problems leak. */
    public List<Dto.ProblemSummary> problemList(boolean includeUnpublished,
                                                Supplier<List<Dto.ProblemSummary>> dbLoader) {
        String key = keyPrefix + (includeUnpublished ? LIST_ADMIN : LIST_PUBLIC);
        return cached(key, listTtlMs, listJitterMs, LIST_TYPE, dbLoader);
    }

    /** Internal judge package (includes hidden cases): never exposed over HTTP, never logged. */
    public List<ProblemMapper.JudgeCase> judgeCases(long versionId,
                                                    Supplier<List<ProblemMapper.JudgeCase>> dbLoader) {
        return cached(keyPrefix + PACKAGE_PREFIX + versionId, packageTtlMs, packageJitterMs,
                PACKAGE_TYPE, dbLoader);
    }

    /** Immutable packages expire naturally. Evict the legacy key during the transition. */
    public void invalidateProblem(long problemId) {
        delete(keyPrefix + "problem:pkg:" + problemId);
        invalidateLists();
    }

    public void invalidateLists() {
        delete(keyPrefix + LIST_PUBLIC);
        delete(keyPrefix + LIST_ADMIN);
    }

    // ---------------------------------------------------------------- internals

    @SuppressWarnings("unchecked")
    private <T> List<T> cached(String key, long ttlMs, long jitterMs,
                               TypeReference<List<T>> type, Supplier<List<T>> dbLoader) {
        if (!gate.up()) {
            return dbLoader.get();
        }
        List<T> hit = read(key, type);
        if (hit != null) {
            return hit;
        }

        CompletableFuture<Object> mine = new CompletableFuture<>();
        CompletableFuture<Object> running = inflight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return (List<T>) running.get(WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                // The leader failed or is slower than the timeout; this request answers itself
                // instead of blocking the user behind another request's database load.
                return dbLoader.get();
            }
        }

        try {
            // Someone may have filled the key between the first miss and winning the flight.
            List<T> second = read(key, type);
            if (second != null) {
                mine.complete(second);
                return second;
            }
            List<T> loaded = dbLoader.get();
            write(key, loaded, ttlMs, jitterMs);
            mine.complete(loaded);
            return loaded;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            // Never leave a completed future in the map: it would leak one entry per key.
            inflight.remove(key, mine);
        }
    }

    private <T> List<T> read(String key, TypeReference<List<T>> type) {
        try {
            String json = gate.template().opsForValue().get(key);
            if (json == null) {
                return null;
            }
            return mapper.readValue(json, type);
        } catch (Exception e) {
            // Unparseable snapshot (schema changed, hand-edited key, partial write): drop it
            // and let the database rebuild it. A broken cache entry is never worth a 500.
            log.debug("cache read failed for {}, evicting: {}", key, e.getMessage());
            delete(key);
            return null;
        }
    }

    private void write(String key, Object value, long ttlMs, long jitterMs) {
        try {
            String json = mapper.writeValueAsString(value);
            long ttl = ttlMs + (jitterMs > 0 ? ThreadLocalRandom.current().nextLong(jitterMs + 1) : 0);
            gate.template().opsForValue().set(key, json, Duration.ofMillis(ttl));
        } catch (Exception e) {
            // A cache we cannot fill is still a working system; the caller already has the rows.
            log.warn("cache write failed for {}: {}", key, e.getMessage());
        }
    }

    private void delete(String key) {
        try {
            if (gate.up()) {
                gate.template().delete(key);
            }
        } catch (Exception e) {
            // Worst case the stale snapshot lives until its TTL expires.
            log.warn("cache eviction failed for {}: {}", key, e.getMessage());
        }
    }

    private static long validTtl(long configured, long fallback, String name) {
        if (configured < MIN_TTL_MS) {
            if (configured > 0) {
                log.warn("judgex.cache.{}={}ms is below {}ms, using {}ms", name, configured, MIN_TTL_MS, fallback);
            }
            return fallback;
        }
        return configured;
    }

    private static long validJitter(long configured, long fallback, String name) {
        if (configured < 0) {
            if (configured != -1) {
                log.warn("judgex.cache.{}={}ms is negative, using {}ms", name, configured, fallback);
            }
            return fallback;
        }
        return configured;
    }
}
