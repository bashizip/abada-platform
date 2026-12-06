package com.abada.engine.lifecycle;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Graceful shutdown of background work (M7 C2).
 *
 * <p>Every background loop that acquires work (due jobs, outbox events, replay cases,
 * the singleton sweeps and refreshes) enters through {@link #tryEnter()} and leaves
 * through {@link #exit()}. When the application context closes (SIGTERM from
 * Kubernetes or {@code docker stop}), this lifecycle stops first, before the web server
 * drains its requests:
 *
 * <ol>
 *   <li>no loop starts new work: {@link #tryEnter()} returns false and a running batch
 *       stops before its next item ({@link #isAccepting()});</li>
 *   <li>the work already running finishes, up to {@code abada.shutdown.drain-timeout};</li>
 *   <li>each registered releaser hands back the leases this instance still holds, so
 *       another instance acquires that work at once instead of after lease expiry.</li>
 * </ol>
 *
 * <p>Releasing is safe even when the drain timed out: every lease holder re-checks its
 * lease under a row lock before it changes state, so released work is never applied
 * twice by the workflow. External side effects stay at-least-once, as documented.
 * Spring Boot marks the instance unready ({@code REFUSING_TRAFFIC}) when the context
 * starts closing, before this runs.
 */
@Component
public class WorkDrain implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkDrain.class);

    /** A releaser hands back the leases one component holds; it returns how many it released. */
    @FunctionalInterface
    public interface LeaseReleaser {
        int release();
    }

    private record NamedReleaser(String name, LeaseReleaser releaser) {
    }

    private final Duration timeout;
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final List<NamedReleaser> releasers = new CopyOnWriteArrayList<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition idle = lock.newCondition();
    private int inFlight;
    private volatile boolean running;

    public WorkDrain(@Value("${abada.shutdown.drain-timeout:5s}") Duration timeout) {
        this.timeout = timeout;
    }

    /** Enters one unit of background work; false once shutdown has begun (do nothing then). */
    public boolean tryEnter() {
        lock.lock();
        try {
            if (!accepting.get()) return false;
            inFlight++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Leaves a unit entered with {@link #tryEnter()}; call it in a {@code finally} block. */
    public void exit() {
        lock.lock();
        try {
            inFlight--;
            if (inFlight <= 0) idle.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Whether new work may still start; a batch checks it between items. */
    public boolean isAccepting() {
        return accepting.get();
    }

    /** Runs {@code work} as one unit of background work; skipped (false) once shutdown has begun. */
    public boolean run(Runnable work) {
        if (!tryEnter()) return false;
        try {
            work.run();
            return true;
        } finally {
            exit();
        }
    }

    /** Registers what to release at shutdown; {@code name} appears in the shutdown log. */
    public void onShutdownRelease(String name, LeaseReleaser releaser) {
        releasers.add(new NamedReleaser(name, releaser));
    }

    /** Stops acquisition, waits for running work, then releases leases. Idempotent. */
    public void drain() {
        if (!accepting.getAndSet(false)) return;
        long started = System.nanoTime();
        boolean finished = awaitIdle();
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        if (finished) {
            log.info("shutdown_drain work_finished waited_ms={}", waitedMs);
        } else {
            log.warn("shutdown_drain timeout={} still_running={}; releasing leases anyway", timeout, inFlightNow());
        }
        for (NamedReleaser named : releasers) {
            try {
                int released = named.releaser().release();
                log.info("shutdown_drain released={} kind={}", released, named.name());
            } catch (RuntimeException exception) {
                // The lease expires on its own; another instance takes the work then.
                log.warn("shutdown_drain release_failed kind={} reason={}", named.name(), exception.getMessage());
            }
        }
    }

    private boolean awaitIdle() {
        long remaining = timeout.toNanos();
        lock.lock();
        try {
            while (inFlight > 0) {
                if (remaining <= 0) return false;
                try {
                    remaining = idle.awaitNanos(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    private int inFlightNow() {
        lock.lock();
        try {
            return inFlight;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        try {
            drain();
        } finally {
            running = false;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * The highest phase stops first: background work drains before the web server's
     * graceful shutdown (phase {@code DEFAULT_PHASE - 1024}), while the database is
     * still open.
     */
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }
}
