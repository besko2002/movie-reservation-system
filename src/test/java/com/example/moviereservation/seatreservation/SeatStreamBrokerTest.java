package com.example.moviereservation.seatreservation;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link SeatStreamBroker} subscription, isolation, cleanup, and post-commit dispatch. */
class SeatStreamBrokerTest {

    @Test
    void broadcastsOnlyToMatchingScheduleAndRemovesFailedEmitters() {
        SeatStreamBroker broker = new SeatStreamBroker(60_000L);
        RecordingEmitter schedule1Emitter = new RecordingEmitter(false);
        RecordingEmitter schedule1DeadEmitter = new RecordingEmitter(true);
        RecordingEmitter schedule2Emitter = new RecordingEmitter(false);

        broker.register(1L, schedule1Emitter);
        broker.register(1L, schedule1DeadEmitter);
        broker.register(2L, schedule2Emitter);

        assertThat(broker.subscriberCount(1L)).isEqualTo(2);
        assertThat(broker.subscriberCount(2L)).isEqualTo(1);

        broker.publish(new SeatChangeEvent(1L, "SEATS_HELD", List.of(10L, 11L), Instant.now()));

        assertThat(schedule1Emitter.sentCount.get()).isEqualTo(1);
        assertThat(schedule2Emitter.sentCount.get()).isZero();
        // Dead emitter was automatically evicted on IOException
        assertThat(broker.subscriberCount(1L)).isEqualTo(1);
    }

    @Test
    void publishAfterCommitWaitsUntilTransactionCommits() {
        SeatStreamBroker broker = new SeatStreamBroker(60_000L);
        RecordingEmitter emitter = new RecordingEmitter(false);
        broker.register(99L, emitter);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            broker.publishAfterCommit(99L, "SEATS_BOOKED", List.of(5L));
            assertThat(emitter.sentCount.get()).isZero();

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            assertThat(emitter.sentCount.get()).isEqualTo(1);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    private static final class RecordingEmitter extends SseEmitter {
        private final boolean failOnSend;
        private final AtomicInteger sentCount = new AtomicInteger();

        RecordingEmitter(boolean failOnSend) {
            super(60_000L);
            this.failOnSend = failOnSend;
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            if (failOnSend) {
                throw new IOException("Client disconnected");
            }
            sentCount.incrementAndGet();
        }
    }
}
