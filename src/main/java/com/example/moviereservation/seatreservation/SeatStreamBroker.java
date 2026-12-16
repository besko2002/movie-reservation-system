package com.example.moviereservation.seatreservation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory Server-Sent Events (SSE) broker keyed by {@code scheduleId} for live seat-map updates.
 *
 * <p>All database-mutating callers publish through {@link #publishAfterCommit(Long, String, List)}
 * so subscribers never observe uncommitted or rolled-back seat transitions. Dead or timed-out
 * emitters are removed automatically via lifecycle callbacks and periodic heartbeat comments.
 */
@Component
public class SeatStreamBroker {

    private static final Logger log = LoggerFactory.getLogger(SeatStreamBroker.class);

    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>> emittersBySchedule =
            new ConcurrentHashMap<>();
    private final long emitterTimeoutMs;

    @Autowired
    public SeatStreamBroker(@Value("${app.sse.timeout-ms:300000}") long emitterTimeoutMs) {
        this.emitterTimeoutMs = emitterTimeoutMs;
    }

    /**
     * Registers a new SSE subscriber for a schedule and sends an initial {@code connected} event.
     *
     * @param scheduleId schedule to observe
     * @return live {@link SseEmitter}
     */
    public SseEmitter subscribe(Long scheduleId) {
        SseEmitter emitter = new SseEmitter(emitterTimeoutMs);
        register(scheduleId, emitter);
        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of("scheduleId", scheduleId, "connectedAt", Instant.now().toString()),
                            MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException ex) {
            removeEmitter(scheduleId, emitter);
            completeQuietly(emitter);
        }
        return emitter;
    }

    /** Package-private hook allowing unit tests to register custom {@link SseEmitter} instances. */
    void register(Long scheduleId, SseEmitter emitter) {
        emittersBySchedule.computeIfAbsent(scheduleId, unused -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> removeEmitter(scheduleId, emitter));
        emitter.onTimeout(() -> {
            removeEmitter(scheduleId, emitter);
            completeQuietly(emitter);
        });
        emitter.onError(ex -> removeEmitter(scheduleId, emitter));
    }

    /**
     * Schedules a {@code seat-change} broadcast to run only after the surrounding database
     * transaction commits. If no transaction is active, broadcasts immediately.
     */
    public void publishAfterCommit(Long scheduleId, String type, List<Long> seatIds) {
        if (scheduleId == null) {
            return;
        }
        SeatChangeEvent event = new SeatChangeEvent(
                scheduleId,
                type,
                seatIds == null ? List.of() : List.copyOf(seatIds),
                Instant.now());
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish(event);
                }
            });
        } else {
            publish(event);
        }
    }

    /** Broadcasts an event to every active subscriber of {@code event.scheduleId()}. */
    public void publish(SeatChangeEvent event) {
        if (event == null || event.scheduleId() == null) {
            return;
        }
        CopyOnWriteArrayList<SseEmitter> emitters = emittersBySchedule.get(event.scheduleId());
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name("seat-change")
                        .data(event, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException ex) {
                log.debug("Removing disconnected SSE subscriber for schedule {}", event.scheduleId());
                removeEmitter(event.scheduleId(), emitter);
                completeQuietly(emitter);
            }
        }
    }

    /** Sends lightweight SSE heartbeat comments to keep reverse-proxy connections alive and reap dead clients. */
    @Scheduled(fixedDelayString = "${app.sse.heartbeat-ms:25000}",
            initialDelayString = "${app.sse.heartbeat-ms:25000}")
    public void sendHeartbeats() {
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : emittersBySchedule.entrySet()) {
            Long scheduleId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                } catch (IOException | IllegalStateException ex) {
                    removeEmitter(scheduleId, emitter);
                    completeQuietly(emitter);
                }
            }
        }
    }

    /** @return number of currently registered subscribers for that schedule */
    public int subscriberCount(Long scheduleId) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersBySchedule.get(scheduleId);
        return emitters == null ? 0 : emitters.size();
    }

    private void removeEmitter(Long scheduleId, SseEmitter emitter) {
        emittersBySchedule.computeIfPresent(scheduleId, (id, list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // Emitter already completed or disconnected.
        }
    }
}
