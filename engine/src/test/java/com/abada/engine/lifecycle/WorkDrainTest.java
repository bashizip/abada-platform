package com.abada.engine.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.abada.engine.core.JobScheduler;
import com.abada.engine.core.LifecycleEventPublisher;
import com.abada.engine.core.OutboxDispatcher;
import com.abada.engine.core.OutboxService;
import com.abada.engine.core.TimerJobCommandService;
import com.abada.engine.observability.EngineMetrics;
import com.abada.engine.persistence.repository.JobRepository;
import io.opentelemetry.api.trace.Tracer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** M7 C2: background work stops, finishes and hands its leases back on shutdown. */
class WorkDrainTest {

    @Test
    void refusesNewWorkOnceDrainingAndRunsReleasersAfterRunningWorkEnds() throws Exception {
        WorkDrain drain = new WorkDrain(Duration.ofSeconds(5));
        List<String> order = new ArrayList<>();
        drain.onShutdownRelease("jobs", () -> {
            synchronized (order) { order.add("released"); }
            return 3;
        });

        assertThat(drain.tryEnter()).isTrue();
        CountDownLatch draining = new CountDownLatch(1);
        Thread stopper = Thread.ofPlatform().start(() -> {
            draining.countDown();
            drain.stop();
        });
        assertThat(draining.await(5, TimeUnit.SECONDS)).isTrue();
        // Wait until shutdown has begun: new work is refused while the running unit goes on.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (drain.isAccepting() && System.nanoTime() < deadline) Thread.sleep(5);
        assertThat(drain.isAccepting()).isFalse();
        assertThat(drain.tryEnter()).isFalse();
        assertThat(drain.run(() -> { throw new AssertionError("must not run during shutdown"); })).isFalse();
        Thread.sleep(100);
        synchronized (order) { assertThat(order).isEmpty(); }

        synchronized (order) { order.add("work finished"); }
        drain.exit();
        stopper.join(5_000);

        assertThat(order).containsExactly("work finished", "released");
        assertThat(drain.isRunning()).isFalse();
    }

    @Test
    void releasesLeasesAnywayWhenRunningWorkOutlastsTheTimeout() {
        WorkDrain drain = new WorkDrain(Duration.ofMillis(100));
        AtomicBoolean released = new AtomicBoolean();
        drain.onShutdownRelease("outbox", () -> { released.set(true); return 1; });
        assertThat(drain.tryEnter()).isTrue();

        long started = System.nanoTime();
        drain.drain();

        assertThat(released).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void aFailingReleaserDoesNotStopTheOthersAndDrainRunsOnce() {
        WorkDrain drain = new WorkDrain(Duration.ofSeconds(1));
        List<String> released = new ArrayList<>();
        drain.onShutdownRelease("broken", () -> { throw new IllegalStateException("database closed"); });
        drain.onShutdownRelease("jobs", () -> { released.add("jobs"); return 0; });

        drain.drain();
        drain.drain();

        assertThat(released).containsExactly("jobs");
    }

    @Test
    void jobSchedulerReleasesItsLeasesAndClaimsNothingDuringShutdown() {
        WorkDrain drain = new WorkDrain(Duration.ofSeconds(1));
        TimerJobCommandService commands = mock(TimerJobCommandService.class);
        JobScheduler scheduler = new JobScheduler(mock(JobRepository.class), mock(EngineMetrics.class),
                mock(Tracer.class), commands, drain);

        drain.drain();
        scheduler.executeDueJobs();

        verify(commands).releaseLeases(anyString());
        verify(commands, never()).claimDue(anyString(), any(), anyInt());
    }

    @Test
    void outboxDispatcherReleasesItsLeasesAndClaimsNothingDuringShutdown() {
        WorkDrain drain = new WorkDrain(Duration.ofSeconds(1));
        OutboxService outbox = mock(OutboxService.class);
        when(outbox.claim(anyString(), anyInt(), any())).thenReturn(List.of());
        OutboxDispatcher dispatcher = new OutboxDispatcher(outbox, mock(LifecycleEventPublisher.class), drain);

        dispatcher.dispatch();
        verify(outbox).claim(anyString(), anyInt(), any());

        drain.drain();
        dispatcher.dispatch();

        verify(outbox).releaseLeases(anyString());
        verify(outbox).claim(anyString(), anyInt(), any());
    }
}
