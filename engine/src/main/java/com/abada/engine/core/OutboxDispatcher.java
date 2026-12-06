package com.abada.engine.core;

import com.abada.engine.lifecycle.WorkDrain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.time.Instant;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "abada.outbox.dispatcher.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxDispatcher {
    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);
    private final OutboxService outbox;
    private final LifecycleEventPublisher publisher;
    private final WorkDrain drain;
    private final String owner = UUID.randomUUID().toString();

    public OutboxDispatcher(OutboxService outbox, LifecycleEventPublisher publisher, WorkDrain drain) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.drain = drain;
        // At shutdown, events leased but not yet delivered go back for another instance.
        drain.onShutdownRelease("outbox", () -> outbox.releaseLeases(owner));
    }

    @Scheduled(fixedDelayString = "${abada.outbox.poll-interval-ms:1000}")
    public void dispatch() {
        if (!drain.tryEnter()) return;
        try {
            dispatchBatch();
        } finally {
            drain.exit();
        }
    }

    private void dispatchBatch() {
        for (PublishedLifecycleEvent event : outbox.claim(owner, 50, Instant.now())) {
            // Shutdown began: the rest of the batch is released, not delivered here.
            if (!drain.isAccepting()) break;
            try {
                publisher.publish(event);
                outbox.markPublished(event.id(), owner, Instant.now());
            } catch (Exception exception) {
                log.warn("Lifecycle event delivery failed for {}: {}", event.id(), exception.getMessage());
                outbox.markFailed(event.id(), owner, exception.getMessage(), Instant.now());
            }
        }
    }
}
