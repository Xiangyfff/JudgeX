package com.judgex.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.judgex.config.JudgexProps;
import com.judgex.repo.ProblemMapper;
import com.judgex.web.dto.Dto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProblemCacheServiceTest {

    private static final String PREFIX = "jx:";

    private final RedisGate gate = mock(RedisGate.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final ObjectMapper mapper = new ObjectMapper();

    private ProblemCacheService cache;

    private final Dto.ProblemSummary summary = new Dto.ProblemSummary(
            1L, "a-plus-b", "A+B", "EASY", "", 1000, 256, true, "STDIN", null, 3, 2, 66.7);

    @BeforeEach
    void setUp() {
        when(gate.up()).thenReturn(true);
        when(gate.template()).thenReturn(redis);
        when(redis.opsForValue()).thenReturn(values);
        cache = new ProblemCacheService(gate, mapper, props());
    }

    @Test
    @DisplayName("公开列表命中缓存时完全不访问数据库")
    void publicListHitSkipsDatabase() throws Exception {
        when(values.get(PREFIX + "problem:list:public"))
                .thenReturn(mapper.writeValueAsString(List.of(summary)));
        AtomicInteger loads = new AtomicInteger();

        List<Dto.ProblemSummary> result = cache.problemList(false, () -> {
            loads.incrementAndGet();
            return List.of();
        });

        assertThat(loads).hasValue(0);
        assertThat(result).hasSize(1);
        assertThat(result.get(0).slug()).isEqualTo("a-plus-b");
    }

    @Test
    @DisplayName("公开列表与管理员列表使用不同 Key，避免草稿题泄露")
    void adminAndPublicUseDifferentKeys() throws Exception {
        when(values.get(anyString())).thenReturn(null);

        cache.problemList(false, () -> List.of());
        cache.problemList(true, () -> List.of());

        // A miss reads once, then re-reads after winning the single-flight.
        verify(values, org.mockito.Mockito.atLeastOnce()).get(PREFIX + "problem:list:public");
        verify(values, org.mockito.Mockito.atLeastOnce()).get(PREFIX + "problem:list:admin");
    }

    @Test
    @DisplayName("未命中时回填缓存，TTL 带随机抖动")
    void missLoadsAndFillsCache() {
        when(values.get(anyString())).thenReturn(null);

        List<Dto.ProblemSummary> result = cache.problemList(false, () -> List.of(summary));

        assertThat(result).containsExactly(summary);
        verify(values).set(eq(PREFIX + "problem:list:public"), anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("判题包使用按版本区分的 Key，并在命中时不查库")
    void judgePackageUsesPerVersionKey() throws Exception {
        ProblemMapper.JudgeCase cs = new ProblemMapper.JudgeCase(
                9L, 1, "1 2", "3", 10, 1000, 256, "STDIN", null);
        when(values.get(PREFIX + "problem:version:7"))
                .thenReturn(mapper.writeValueAsString(List.of(cs)));
        AtomicInteger loads = new AtomicInteger();

        List<ProblemMapper.JudgeCase> result = cache.judgeCases(7, () -> {
            loads.incrementAndGet();
            return List.of();
        });

        assertThat(loads).hasValue(0);
        assertThat(result).containsExactly(cs);
    }

    @Test
    void failedEvictionCannotSelectAnotherVersionsCases() throws Exception {
        var old = new ProblemMapper.JudgeCase(1, 1, "1", "old", 10, 1000, 256, "STDIN", null);
        var current = new ProblemMapper.JudgeCase(1, 1, "1", "new", 10, 2000, 256, "STDIN", null);
        when(values.get(PREFIX + "problem:version:7")).thenReturn(mapper.writeValueAsString(List.of(old)));
        when(redis.delete(PREFIX + "problem:pkg:3")).thenThrow(new IllegalStateException("offline"));
        cache.invalidateProblem(3);
        assertThat(cache.judgeCases(8, () -> List.of(current))).containsExactly(current);
        assertThat(cache.judgeCases(7, List::of)).containsExactly(old);
    }

    @Test
    @DisplayName("坏 JSON 只删 Key 并回退数据库，不向上抛异常")
    void brokenJsonEvictsAndFallsBack() {
        when(values.get(anyString())).thenReturn("{not-json");

        List<Dto.ProblemSummary> result = cache.problemList(false, () -> List.of(summary));

        assertThat(result).containsExactly(summary);
        // Eviction may run on the first read and again on the post-win recheck.
        verify(redis, org.mockito.Mockito.atLeastOnce()).delete(PREFIX + "problem:list:public");
    }

    @Test
    @DisplayName("Redis 不可用时直接走数据库，连 GET 都不发")
    void redisDownBypassesCache() {
        when(gate.up()).thenReturn(false);

        List<Dto.ProblemSummary> result = cache.problemList(false, () -> List.of(summary));

        assertThat(result).containsExactly(summary);
        verify(values, never()).get(anyString());
        verify(values, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("同一 Key 并发未命中时只查一次数据库")
    void concurrentMissLoadsOnce() throws Exception {
        when(values.get(anyString())).thenReturn(null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<Dto.ProblemSummary>> first = pool.submit(() -> cache.problemList(false, () -> {
                loads.incrementAndGet();
                entered.countDown();
                try {
                    release.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of(summary);
            }));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            Future<List<Dto.ProblemSummary>> second = pool.submit(() -> cache.problemList(false, () -> {
                loads.incrementAndGet();
                return List.of(summary);
            }));
            Thread.sleep(100);
            release.countDown();

            assertThat(first.get(3, TimeUnit.SECONDS)).containsExactly(summary);
            assertThat(second.get(3, TimeUnit.SECONDS)).containsExactly(summary);
            assertThat(loads).hasValue(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("管理端失效删除列表与判题包三类 Key")
    void invalidateRemovesListsAndPackage() {
        cache.invalidateProblem(7);

        verify(redis, times(1)).delete(PREFIX + "problem:list:public");
        verify(redis, times(1)).delete(PREFIX + "problem:list:admin");
        verify(redis, times(1)).delete(PREFIX + "problem:pkg:7");
    }

    private static JudgexProps props() {
        return new JudgexProps("s", 1, null, null, null,
                new JudgexProps.Redis(true, PREFIX), null,
                new JudgexProps.Cache(5000, 1000, 3_600_000, 300_000));
    }
}
