package com.abada.engine.core;

import com.abada.engine.lifecycle.WorkDrain;
import com.abada.engine.observability.EngineMetrics;
import com.abada.engine.observability.TraceLogContext;
import com.abada.engine.persistence.entity.JobEntity;
import com.abada.engine.persistence.repository.JobRepository;
import io.micrometer.core.instrument.Timer;
import io.micrometer.tracing.annotation.SpanTag;
import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class JobScheduler {

    private static final Logger log = LoggerFactory.getLogger(JobScheduler.class);

    private final JobRepository jobRepository;
    private final EngineMetrics engineMetrics;
    private final Tracer tracer;
    private final TimerJobCommandService commands;
    private final WorkDrain drain;
    private AbadaEngine abadaEngine;
    private final String leaseOwner = UUID.randomUUID().toString();

    @Autowired
    public JobScheduler(JobRepository jobRepository, EngineMetrics engineMetrics, Tracer tracer,
            TimerJobCommandService commands, WorkDrain drain) {
        this.jobRepository = jobRepository;
        this.engineMetrics = engineMetrics;
        this.tracer = tracer;
        this.commands = commands;
        this.drain = drain;
        // At shutdown, leased jobs not yet run go back to AVAILABLE for another instance.
        drain.onShutdownRelease("jobs", () -> commands.releaseLeases(leaseOwner));
    }

    // Using setter injection to resolve circular dependency with AbadaEngine
    public void setAbadaEngine(AbadaEngine abadaEngine) {
        this.abadaEngine = abadaEngine;
    }

    /**
     * Creates and persists a new job to be executed at a specific time.
     */
    @WithSpan("abada.job.schedule")
    void scheduleJob(@SpanTag("process.instance.id") String processInstanceId,
                           @SpanTag("event.id") String eventId,
                           String tokenId,
                           @SpanTag("execution.timestamp") Instant executionTimestamp) {
        Span span = tracer.spanBuilder("abada.job.schedule").startSpan();
        
        try (var scope = TraceLogContext.open(span)) {
            List<JobEntity.Status> pending = List.of(JobEntity.Status.AVAILABLE, JobEntity.Status.LEASED);
            boolean scheduled = tokenId != null
                    ? jobRepository.existsByProcessInstanceIdAndTokenIdAndKindAndStatusIn(processInstanceId, tokenId,
                            JobEntity.Kind.EVENT, pending)
                            || jobRepository.existsByProcessInstanceIdAndEventIdAndTokenIdIsNullAndStatusIn(
                                    processInstanceId, eventId, pending)
                    : jobRepository.existsByProcessInstanceIdAndEventIdAndStatusIn(processInstanceId, eventId, pending);
            if (scheduled) {
                return;
            }
            JobEntity job = new JobEntity(processInstanceId, eventId, executionTimestamp);
            job.setTokenId(tokenId);
            jobRepository.save(job);
            
            span.setAttribute("job.id", job.getId());
            span.setAttribute("process.instance.id", processInstanceId);
            span.setAttribute("event.id", eventId);
            span.setAttribute("execution.timestamp", executionTimestamp.toString());
            span.setAttribute("job.type", "TIMER");
            
            log.info("Scheduled job {} for instance {} at {}", job.getId(), processInstanceId, executionTimestamp);
        } catch (Exception e) {
            span.recordException(e);
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, e.getMessage());
            throw e;
        } finally {
            span.end();
        }
    }

    /**
     * Schedules a task's boundary timeout or SLA escalation for the token that
     * just entered it. At most one pending job per token and kind: the caller
     * holds the instance lock, which serialises this check.
     */
    void scheduleTaskJob(String processInstanceId, String activityId, String tokenId, JobEntity.Kind kind,
            String boundaryId, Instant executionTimestamp) {
        List<JobEntity.Status> pending = List.of(JobEntity.Status.AVAILABLE, JobEntity.Status.LEASED);
        if (jobRepository.existsByProcessInstanceIdAndTokenIdAndKindAndStatusIn(processInstanceId, tokenId, kind,
                pending)) {
            return;
        }
        JobEntity job = new JobEntity(processInstanceId, activityId, executionTimestamp);
        job.setTokenId(tokenId);
        job.setKind(kind);
        job.setBoundaryId(boundaryId);
        jobRepository.save(job);
        log.info("Scheduled {} job {} for instance {} at {}", kind, job.getId(), processInstanceId,
                executionTimestamp);
    }

    /**
     * Schedules the job that resumes a parent token once its child ended, in
     * the child's command; at most one per child. Returns its id, or null when
     * one already exists.
     */
    String scheduleChildDone(String parentInstanceId, String activityId, String parentTokenId,
            String childInstanceId) {
        if (jobRepository.existsByKindAndRelatedInstanceId(JobEntity.Kind.CHILD_DONE, childInstanceId)) {
            return null;
        }
        JobEntity job = new JobEntity(parentInstanceId, activityId, Instant.now());
        job.setTokenId(parentTokenId);
        job.setKind(JobEntity.Kind.CHILD_DONE);
        job.setRelatedInstanceId(childInstanceId);
        jobRepository.save(job);
        log.info("Scheduled CHILD_DONE job {} for parent {} (child {})", job.getId(), parentInstanceId,
                childInstanceId);
        return job.getId();
    }

    /**
     * Runs one job now, off the caller's thread (after its transaction
     * committed). The poller remains the fallback: if this run loses the
     * claim or fails, the job stays durable and is picked up later.
     */
    void runSoon(String jobId) {
        // During shutdown the job stays AVAILABLE; another instance's poller runs it.
        if (!drain.tryEnter()) return;
        Thread.ofVirtual().name("abada-job-" + jobId).start(() -> {
            try {
                if (commands.claim(jobId, leaseOwner, Instant.now())) {
                    if (commands.execute(jobId, leaseOwner, Instant.now())) {
                        engineMetrics.recordJobExecuted("CHILD_DONE");
                    }
                }
            } catch (Exception exception) {
                log.warn("Immediate run of job {} failed; the poller retries it: {}", jobId, exception.getMessage());
                try {
                    commands.recordFailure(jobId, exception.getMessage());
                } catch (Exception ignored) {
                    // The lease expires and the poller reclaims the job.
                }
            } finally {
                drain.exit();
            }
        });
    }

    /**
     * Periodically polls the database for due jobs.
     */
    @Scheduled(
            fixedDelayString = "${abada.jobs.poll-interval-ms:60000}",
            initialDelayString = "${abada.jobs.initial-delay-ms:60000}")
    @WithSpan("abada.job.execute.due")
    public void executeDueJobs() {
        if (!drain.tryEnter()) return;
        try {
            executeDueJobsNow();
        } finally {
            drain.exit();
        }
    }

    private void executeDueJobsNow() {
        Span span = tracer.spanBuilder("abada.job.execute.due").startSpan();
        
        try (var scope = TraceLogContext.open(span)) {
            if (abadaEngine == null) {
                // Engine may not be ready during initial startup
                return;
            }
            log.debug("Checking for due jobs...");
            Instant now = Instant.now();
            List<JobEntity> dueJobs = commands.claimDue(leaseOwner, now, 50);

            span.setAttribute("due.jobs.count", dueJobs.size());

            if (dueJobs.isEmpty()) {
                return;
            }

            log.info("Found {} due jobs to execute.", dueJobs.size());

            for (JobEntity job : dueJobs) {
                // Shutdown began: the rest of the batch is released, not run here.
                if (!drain.isAccepting()) break;
                Timer.Sample sample = engineMetrics.startJobExecutionTimer();
                Span jobSpan = tracer.spanBuilder("abada.job.execute").startSpan();
                
                try (var jobScope = TraceLogContext.open(jobSpan)) {
                    jobSpan.setAttribute("job.id", job.getId());
                    jobSpan.setAttribute("process.instance.id", job.getProcessInstanceId());
                    jobSpan.setAttribute("event.id", job.getEventId());
                    jobSpan.setAttribute("job.type", "TIMER");
                    
                    boolean executed = commands.execute(job.getId(), leaseOwner, now);
                    if (!executed) continue;
                    
                    engineMetrics.recordJobExecuted("TIMER");
                    engineMetrics.recordJobExecutionTime(sample, "TIMER");
                    
                    log.info("Executed job {}", job.getId());
                } catch (Exception e) {
                    engineMetrics.recordJobFailed("TIMER");
                    jobSpan.recordException(e);
                    jobSpan.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, e.getMessage());
                    log.error("Failed to execute job {}: {}", job.getId(), e.getMessage(), e);
                    commands.recordFailure(job.getId(), e.getMessage());
                } finally {
                    jobSpan.end();
                }
            }
        } finally {
            span.end();
        }
    }
}
