package com.judgex.service;

import com.judgex.redis.ProblemCacheService;
import com.judgex.repo.ProblemMapper;
import com.judgex.repo.ProblemStatsMapper;
import com.judgex.web.dto.Dto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProblemAdminServiceTest {

    private final ProblemMapper problems = mock(ProblemMapper.class);
    private final ProblemStatsMapper stats = mock(ProblemStatsMapper.class);
    private final ProblemCacheService cache = mock(ProblemCacheService.class);

    private final ProblemAdminService service = new ProblemAdminService(problems, stats, cache, versions());

    private ProblemVersionService versions() {
        var mapper = mock(com.judgex.repo.ProblemVersionMapper.class);
        when(mapper.advance(anyLong())).thenReturn(1);
        when(mapper.snapshot(anyLong())).thenReturn(1);
        return new ProblemVersionService(mapper);
    }

    private final Dto.ProblemUpsertRequest request = new Dto.ProblemUpsertRequest(
            "two-sum", "两数之和", "EASY", "数组", "题目", 1000, 256, true,
            "FUNCTION", "int[] twoSum(int[] nums, int target)");

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("新建题目时初始化零值统计行")
    void createEnsuresStatsRow() {
        when(problems.insert(request)).thenReturn(11L);

        assertThat(service.create(request)).isEqualTo(11L);

        verify(stats).ensure(11L);
        verify(cache).invalidateProblem(11L);
    }

    @Test
    @DisplayName("事务尚未提交时不动缓存，提交后才失效")
    void invalidationWaitsForCommit() {
        when(problems.insert(request)).thenReturn(11L);
        TransactionSynchronizationManager.initSynchronization();

        service.create(request);

        verify(cache, never()).invalidateProblem(anyLong());

        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        assertThat(syncs).hasSize(1);
        syncs.forEach(TransactionSynchronization::afterCommit);

        verify(cache).invalidateProblem(11L);
    }

    @Test
    @DisplayName("事务回滚时不删缓存，因为数据库里还是旧数据")
    void rollbackDoesNotInvalidate() {
        when(problems.insert(request)).thenReturn(11L);
        TransactionSynchronizationManager.initSynchronization();

        service.create(request);
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        verify(cache, never()).invalidateProblem(anyLong());
    }

    @Test
    @DisplayName("替换测试用例后使判题包失效")
    void replaceCasesInvalidatesPackage() {
        service.replaceCases(5L, List.of(new Dto.TestCaseUpsertRequest(null, "1 2", "3", 10, false)));

        verify(problems).replaceCases(5L, List.of(new Dto.TestCaseUpsertRequest(null, "1 2", "3", 10, false)));
        verify(cache).invalidateProblem(5L);
    }

    @Test
    @DisplayName("缓存失效抛异常不能影响管理端写操作")
    void cacheFailureDoesNotBreakAdminWrite() {
        org.mockito.Mockito.doThrow(new IllegalStateException("redis down"))
                .when(cache).invalidateProblem(5L);

        service.update(5L, request);

        verify(problems).update(5L, request);
    }
}
