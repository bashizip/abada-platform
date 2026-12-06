package com.abada.engine.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;

/** M7 C2: with migration off, start-up waits for the migration step instead of failing validation. */
class ExternalMigrationWaitTest {

    @Test
    void waitsWhileMigrationsArePendingThenGoesOn() {
        MigrationInfo pending = mock(MigrationInfo.class);
        when(pending.getVersion()).thenReturn(MigrationVersion.fromVersion("60"));
        MigrationInfoService info = mock(MigrationInfoService.class);
        when(info.pending()).thenReturn(new MigrationInfo[] {pending}, new MigrationInfo[] {pending},
                new MigrationInfo[0]);
        Flyway flyway = mock(Flyway.class);
        when(flyway.info()).thenReturn(info);

        ExternalMigrationWait.await(flyway, Duration.ofSeconds(10), Duration.ofMillis(10));

        verify(info, times(3)).pending();
        verify(flyway, times(0)).migrate();
    }

    @Test
    void keepsWaitingWhileTheDatabaseIsUnreachable() {
        MigrationInfoService info = mock(MigrationInfoService.class);
        when(info.pending()).thenReturn(new MigrationInfo[0]);
        Flyway flyway = mock(Flyway.class);
        when(flyway.info()).thenThrow(new IllegalStateException("connection refused")).thenReturn(info);

        ExternalMigrationWait.await(flyway, Duration.ofSeconds(10), Duration.ofMillis(10));

        verify(flyway, times(2)).info();
    }

    @Test
    void failsWithAnActionableMessageAfterTheTimeout() {
        MigrationInfo pending = mock(MigrationInfo.class);
        when(pending.getVersion()).thenReturn(MigrationVersion.fromVersion("60"));
        MigrationInfoService info = mock(MigrationInfoService.class);
        when(info.pending()).thenReturn(new MigrationInfo[] {pending});
        Flyway flyway = mock(Flyway.class);
        when(flyway.info()).thenReturn(info);

        assertThatThrownBy(() -> ExternalMigrationWait.await(flyway, Duration.ofMillis(50), Duration.ofMillis(10)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("1 pending, next 60")
                .hasMessageContaining("ABADA_MODE=migrate");
        verify(flyway, times(0)).migrate();
    }

    @Test
    void migrationModeIsSelectedOnlyByAbadaModeMigrate() {
        assertThat(SchemaMigrationJob.requested("migrate")).isTrue();
        assertThat(SchemaMigrationJob.requested(" MIGRATE ")).isTrue();
        assertThat(SchemaMigrationJob.requested(null)).isFalse();
        assertThat(SchemaMigrationJob.requested("")).isFalse();
        assertThat(SchemaMigrationJob.requested("server")).isFalse();
    }
}
