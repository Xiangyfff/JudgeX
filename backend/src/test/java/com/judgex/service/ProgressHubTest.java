package com.judgex.service;

import com.judgex.redis.JudgeProgressPublisher;
import com.judgex.web.dto.Dto;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ProgressHubTest {
    private final ProgressSnapshotService snapshots = mock(ProgressSnapshotService.class);
    private final JudgeProgressPublisher publisher = mock(JudgeProgressPublisher.class);
    private final ProgressHub hub = new ProgressHub(snapshots, publisher);

    private ProgressSnapshotService.Snapshot snapshot(int attempt, String status) {
        var row = new Dto.SubmissionRow(1, 2, "user", 3, "Title", "slug", "python",
                status, "DONE".equals(status) ? "AC" : null, 0, 0, 0, 1, "date", null);
        return new ProgressSnapshotService.Snapshot(attempt,
                new Dto.SubmissionDetail(row, "", null, List.of()));
    }

    @Test
    void completionRacingInitialSnapshotCannotBeLost() throws Exception {
        var loading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(snapshots.load(1, true)).thenAnswer(call -> {
            loading.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return snapshot(1, "RUNNING");
        });
        when(snapshots.load(1, false)).thenReturn(snapshot(1, "DONE"));
        var pool = Executors.newFixedThreadPool(2);
        try {
            var connected = pool.submit(() -> hub.subscribeSubmission(1));
            assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(hub.openStreams()).isOne();
            var completion = pool.submit(() -> hub.refresh(1));
            release.countDown();
            connected.get(5, TimeUnit.SECONDS);
            completion.get(5, TimeUnit.SECONDS);
            hub.refresh(1);
            assertThat(hub.openStreams()).isZero();
            verify(snapshots).load(1, false);
            verifyNoInteractions(publisher);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void missingHintIsRepairedAndTerminalReconnectIsClosed() {
        when(snapshots.load(1, true)).thenReturn(snapshot(1, "RUNNING"), snapshot(2, "DONE"));
        when(snapshots.load(1, false)).thenReturn(snapshot(1, "QUEUED"),
                snapshot(2, "RUNNING"), snapshot(2, "DONE"));
        hub.subscribeSubmission(1);
        hub.reconcile();
        hub.reconcile();
        assertThat(hub.openStreams()).isOne();
        hub.reconcile();
        assertThat(hub.openStreams()).isZero();
        hub.subscribeSubmission(1);
        assertThat(hub.openStreams()).isZero();
    }
}
