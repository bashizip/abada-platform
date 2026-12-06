package com.abada.engine.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.OutboxService;
import com.abada.engine.core.TimerJobCommandService;
import com.abada.engine.core.model.TaskInstance;
import com.abada.engine.persistence.entity.JobEntity;
import com.abada.engine.persistence.repository.JobRepository;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * M7 C2 on PostgreSQL: a replica that shuts down hands its leases back, so another
 * replica takes the work at once instead of after lease expiry; and the schema is
 * migrated by a separate step while engines started with migration off wait for it.
 */
@Testcontainers
class PostgresGracefulShutdownTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("abada_graceful_shutdown")
                    .withUsername("abada")
                    .withPassword("abada");

    @Test
    void shutdownReleasesLeasedJobsAndOutboxEventsForAnotherReplicaAtOnce() {
        String instanceId;
        Instant claimedAt;
        String jobId;
        List<String> leasedEvents;
        try (ConfigurableApplicationContext stopping = startApplication(POSTGRES.getJdbcUrl())) {
            stopping.getBean(DatabaseTestHelper.class).cleanup();
            AbadaEngine engine = stopping.getBean(AbadaEngine.class);
            deploy(engine, "/bpmn/timer-event-test.bpmn");
            instanceId = engine.startProcess("TimerEventProcess", "test-user", Map.of()).getId();
            TaskInstance initial = engine.getTaskManager().getTasksForProcessInstance(instanceId).getFirst();
            engine.completeTask(initial.getId(), "test-user", List.of(), Map.of());

            claimedAt = Instant.now().plusSeconds(2);
            TimerJobCommandService jobs = stopping.getBean(TimerJobCommandService.class);
            var claimed = jobs.claimDue("stopping-replica", claimedAt, 10);
            assertThat(claimed).hasSize(1);
            jobId = claimed.getFirst().getId();
            OutboxService outbox = stopping.getBean(OutboxService.class);
            leasedEvents = new ArrayList<>(outbox.claim("stopping-replica", 100, Instant.now()).stream()
                    .map(event -> event.id()).toList());
            assertThat(leasedEvents).isNotEmpty();

            // What the replica's job poller and outbox dispatcher register for their own owner.
            WorkDrain drain = stopping.getBean(WorkDrain.class);
            drain.onShutdownRelease("test-jobs", () -> jobs.releaseLeases("stopping-replica"));
            drain.onShutdownRelease("test-outbox", () -> outbox.releaseLeases("stopping-replica"));
        } // SIGTERM: the context closes and the drain releases the leases.

        try (ConfigurableApplicationContext survivor = startApplication(POSTGRES.getJdbcUrl())) {
            JobEntity released = survivor.getBean(JobRepository.class).findById(jobId).orElseThrow();
            assertThat(released.getStatus()).isEqualTo(JobEntity.Status.AVAILABLE);
            assertThat(released.getLeaseOwner()).isNull();
            assertThat(released.getAttempts()).as("the released claim is not an attempt").isZero();

            // Well before the 120 s lease would have expired.
            TimerJobCommandService jobs = survivor.getBean(TimerJobCommandService.class);
            var taken = jobs.claimDue("surviving-replica", claimedAt, 10);
            assertThat(taken).extracting(JobEntity::getId).containsExactly(jobId);
            assertThat(jobs.execute(jobId, "surviving-replica", claimedAt)).isTrue();
            assertThat(survivor.getBean(AbadaEngine.class).getTaskManager().getTasksForProcessInstance(instanceId))
                    .extracting(TaskInstance::getTaskDefinitionKey).containsExactly("FinalTask");

            // Well before the 30 s outbox lease would have expired.
            var redelivered = survivor.getBean(OutboxService.class).claim("surviving-replica", 100, Instant.now());
            assertThat(redelivered).extracting(event -> event.id()).containsAll(leasedEvents);
        }
    }

    @Test
    void engineWithMigrationOffWaitsUnreadyUntilTheMigrationStepRunsThenStarts() throws Exception {
        String url = createDatabase("abada_migration_job");

        // An engine pod that starts before the migration Job: it waits, it does not fail validation.
        CompletableFuture<ConfigurableApplicationContext> early = CompletableFuture.supplyAsync(
                () -> startApplication(url, "abada.migration.on-start=false", "abada.migration.wait-timeout=120s",
                        "abada.migration.poll-interval=500ms"));
        Thread.sleep(3_000);
        assertThat(early).isNotDone();
        assertThat(appliedMigrations(url)).isZero();

        // The Helm Job: ABADA_MODE=migrate with the engine image.
        assertThat(SchemaMigrationJob.run(new String[] {
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.profiles.active=prod"})).isZero();
        int applied = appliedMigrations(url);
        assertThat(applied).isPositive();

        try (ConfigurableApplicationContext engine = early.get(120, TimeUnit.SECONDS)) {
            assertThat(engine.isActive()).isTrue();
        }
        // The waiting engine applied nothing itself, and a second Job run is a no-op.
        assertThat(appliedMigrations(url)).isEqualTo(applied);
        assertThat(SchemaMigrationJob.run(new String[] {
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.profiles.active=prod"})).isZero();
        assertThat(appliedMigrations(url)).isEqualTo(applied);
    }

    @Test
    void engineWithMigrationOffFailsClearlyWhenNoMigrationStepEverRuns() throws Exception {
        String url = createDatabase("abada_migration_missing");

        assertThatThrownBy(() -> startApplication(url, "abada.migration.on-start=false",
                "abada.migration.wait-timeout=2s", "abada.migration.poll-interval=200ms"))
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause().hasMessageContaining("ABADA_MODE=migrate");
    }

    private static String createDatabase(String name) throws Exception {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute("create database " + name);
        }
        return POSTGRES.getJdbcUrl().replace("/abada_graceful_shutdown", "/" + name);
    }

    private static int appliedMigrations(String url) throws Exception {
        try (Connection connection = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            try (ResultSet table = statement.executeQuery(
                    "select count(*) from information_schema.tables where table_name = 'flyway_schema_history'")) {
                table.next();
                if (table.getInt(1) == 0) return 0;
            }
            try (ResultSet rows = statement.executeQuery(
                    "select count(*) from flyway_schema_history where success")) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static void deploy(AbadaEngine engine, String resource) {
        try (InputStream bpmn = PostgresGracefulShutdownTest.class.getResourceAsStream(resource)) {
            assertThat(bpmn).isNotNull();
            engine.deploy(bpmn);
        } catch (Exception exception) {
            throw new AssertionError("Could not deploy " + resource, exception);
        }
    }

    private static ConfigurableApplicationContext startApplication(String url, String... extra) {
        List<String> properties = new ArrayList<>(List.of(
                "server.port=0",
                "spring.datasource.url=" + url,
                "spring.datasource.username=" + POSTGRES.getUsername(),
                "spring.datasource.password=" + POSTGRES.getPassword(),
                "spring.datasource.driver-class-name=org.postgresql.Driver",
                "spring.datasource.hikari.maximum-pool-size=3",
                "spring.datasource.hikari.minimum-idle=1",
                "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.flyway.enabled=true",
                "spring.task.scheduling.enabled=false",
                "abada.outbox.dispatcher.enabled=false",
                "abada.security.mode=disabled",
                "otel.sdk.disabled=true",
                "management.tracing.enabled=false",
                "management.otlp.metrics.export.enabled=false",
                // A context that fails on purpose must not leave its meter registry in
                // Micrometer's global registry, where later tests would record into it.
                "management.metrics.use-global-registry=false"));
        properties.addAll(List.of(extra));
        return new SpringApplicationBuilder(AbadaEngineApplication.class)
                .web(WebApplicationType.SERVLET)
                .initializers(context -> TestPropertySourceUtils.addInlinedPropertiesToEnvironment(
                        context, properties.toArray(String[]::new)))
                .run("--spring.profiles.active=test");
    }
}
