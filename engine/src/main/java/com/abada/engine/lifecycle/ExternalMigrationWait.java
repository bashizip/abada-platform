package com.abada.engine.lifecycle;

import java.time.Duration;
import java.time.Instant;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@code ABADA_MIGRATE_ON_START=false} (M7 C2): the engine does not migrate the schema
 * itself; a separate step does ({@code ABADA_MODE=migrate}, the Helm migration Job).
 *
 * <p>Instead of migrating, start-up waits until no migration of this version is pending,
 * then goes on to Hibernate's {@code validate}. While it waits the application is not
 * started, so the pod stays unready instead of failing schema validation in a loop; past
 * {@code abada.migration.wait-timeout} it fails with a clear message. Compose installs
 * keep the default ({@code true}) and migrate on start as before.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "abada.migration.on-start", havingValue = "false")
public class ExternalMigrationWait {

    private static final Logger log = LoggerFactory.getLogger(ExternalMigrationWait.class);

    @Bean
    FlywayMigrationStrategy awaitExternalMigration(
            @Value("${abada.migration.wait-timeout:10m}") Duration timeout,
            @Value("${abada.migration.poll-interval:5s}") Duration pollInterval) {
        return flyway -> await(flyway, timeout, pollInterval);
    }

    static void await(Flyway flyway, Duration timeout, Duration pollInterval) {
        Instant deadline = Instant.now().plus(timeout);
        while (true) {
            MigrationInfo[] pending;
            try {
                pending = flyway.info().pending();
            } catch (RuntimeException unreachable) {
                // The database may not answer yet; keep waiting within the same deadline.
                pending = null;
                log.info("schema_migration_wait database_unavailable reason={}", unreachable.getMessage());
            }
            if (pending != null && pending.length == 0) {
                log.info("schema_migration_wait schema_current");
                return;
            }
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException("The database schema is not migrated after " + timeout
                        + (pending == null ? " (database unreachable)" : " (" + pending.length + " pending, next "
                                + pending[0].getVersion() + ")")
                        + ". Run the migration step (ABADA_MODE=migrate, the Helm migration Job) "
                        + "or start with ABADA_MIGRATE_ON_START=true.");
            }
            if (pending != null) {
                log.info("schema_migration_wait pending={} next={}; waiting for the migration step",
                        pending.length, pending[0].getVersion());
            }
            try {
                Thread.sleep(pollInterval.toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for the schema migration", interrupted);
            }
        }
    }
}
