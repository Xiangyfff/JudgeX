package com.judgex.service;

import com.judgex.web.dto.Dto;
import com.judgex.redis.JudgeProgressPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Fan-out for live judge progress. Per-submission emitters plus one global feed
 * that drives the dashboard. Emitters are removed on completion, timeout or error.
 */
@Component
public class ProgressHub {

    private static final long TIMEOUT_MS = 180_000L;

    private final Map<Long, CopyOnWriteArrayList<Stream>> bySubmission = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<SseEmitter> global = new CopyOnWriteArrayList<>();
    private final ProgressSnapshotService snapshots;
    private final JudgeProgressPublisher publisher;

    public ProgressHub(ProgressSnapshotService snapshots, JudgeProgressPublisher publisher) {
        this.snapshots = snapshots;
        this.publisher = publisher;
    }

    public SseEmitter subscribeSubmission(long id) {
        Stream stream = new Stream(id);
        stream.emitter.onCompletion(stream::close);
        stream.emitter.onTimeout(stream::close);
        stream.emitter.onError(e -> stream.close());
        bySubmission.compute(id, (key, streams) -> {
            if (streams == null) streams = new CopyOnWriteArrayList<>();
            streams.add(stream);
            return streams;
        });
        // The listener is visible before reading. Concurrent hints serialize with this load.
        stream.refresh();
        return stream.emitter;
    }

    private final class Stream {
        final long id;
        final SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        private ProgressSnapshotService.Snapshot previous;
        private boolean closed;

        Stream(long id) {
            this.id = id;
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            bySubmission.computeIfPresent(id, (key, streams) -> {
                streams.remove(this);
                return streams.isEmpty() ? null : streams;
            });
        }

        synchronized void refresh() {
            if (closed) return;
            try {
                var next = snapshots.load(id, previous == null);
                if (next == null) {
                    close();
                    emitter.complete();
                    return;
                }
                var detail = next.detail();
                var row = detail.row();
                boolean done = "DONE".equals(row.status());
                if (previous == null) {
                    emitter.send(SseEmitter.event().name("snapshot").data(Map.of(
                            "submission", detail, "attempt", next.attempt())));
                } else {
                    boolean reset = next.attempt() != previous.attempt()
                            || (!done && !row.status().equals(previous.detail().row().status()));
                    if (reset) {
                        event("status", Map.of("status", row.status(), "submissionId", id,
                                "attempt", next.attempt(), "reset", true));
                    }
                    if (!done && detail.compileOutput() != null && (reset || previous.detail().compileOutput() == null)) {
                        event("compiled", Map.of("log", detail.compileOutput()));
                    }
                    int start = reset ? 0 : previous.detail().cases().size();
                    for (int i = start; i < detail.cases().size(); i++) {
                        var c = detail.cases().get(i);
                        event("case", Map.of("ordinal", c.ordinal(), "verdict", c.verdict(),
                                "timeMs", c.timeMs(), "passed", row.passedCases(), "total", row.totalCases()));
                    }
                    if (done) {
                        event("submission:done", Map.of("row", row, "cases", detail.cases(),
                                "compileOutput", detail.compileOutput() == null ? "" : detail.compileOutput()));
                    }
                }
                previous = next;
                if (done) {
                    close();
                    emitter.complete();
                }
            } catch (Exception ex) {
                close();
                emitter.completeWithError(ex);
            }
        }

        private void event(String name, Object data) throws IOException {
            emitter.send(SseEmitter.event().name(name).data(new Dto.EventEnvelope(name, id, data)));
        }
    }

    public void refresh(long id) {
        var streams = bySubmission.get(id);
        if (streams != null) streams.forEach(Stream::refresh);
    }

    @Scheduled(fixedDelay = 2000)
    public void reconcile() {
        bySubmission.keySet().forEach(this::refresh);
    }

    public SseEmitter subscribeGlobal() {
        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        global.add(emitter);
        Runnable cleanup = () -> global.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());
        return emitter;
    }

    public void queuedAfterCommit(long id) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                publish(id, "status", Map.of("status", "QUEUED", "submissionId", id));
            }
        });
    }

    public void publish(long submissionId, String type, Object payload) {
        refresh(submissionId);
        publisher.changed(submissionId);
        if (!"compiled".equals(type)) {
            send(global, type, new Dto.EventEnvelope(type, submissionId, payload));
        }
    }

    public void finish(Dto.SubmissionRow row) {
        publish(row.id(), "submission:done", Map.of("row", row));
    }

    private void send(List<SseEmitter> emitters, String event, Object data) {
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name(event).data(data));
            } catch (IOException | IllegalStateException e) {
                emitters.remove(emitter);
            }
        }
    }

    public int openStreams() {
        return bySubmission.values().stream().mapToInt(List::size).sum() + global.size();
    }

    /** Called by the janitor so a dead browser tab cannot pin resources forever. */
    public void sweep() {
        global.removeIf(e -> {
            try {
                e.send(SseEmitter.event().name("ping").data(Map.of("t", System.currentTimeMillis())));
                return false;
            } catch (Exception ex) {
                return true;
            }
        });
    }
}
