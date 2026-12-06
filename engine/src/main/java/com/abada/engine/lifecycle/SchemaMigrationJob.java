package com.abada.engine.lifecycle;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

/**
 * {@code ABADA_MODE=migrate} (M7 C2): applies the Flyway migrations and exits, without
 * starting the engine. The Helm chart runs it as a pre-install / pre-upgrade Job with
 * the engine image, so the schema changes once per upgrade, before any new engine pod
 * starts; the engine pods then run with {@code ABADA_MIGRATE_ON_START=false}.
 *
 * <p>Only the data source and Flyway are configured, from the same properties and
 * profiles as the engine ({@code spring.flyway.*}, {@code SPRING_DATASOURCE_*}), so the
 * Job applies exactly the migrations an engine start would. No component of the engine
 * is created: no web server, scheduler or worker loop runs. Compose installs never set
 * this mode and keep migrating on start.
 */
public final class SchemaMigrationJob {

    /** The environment variable that selects this mode, and its value. */
    public static final String MODE_VARIABLE = "ABADA_MODE";
    public static final String MIGRATE = "migrate";

    private SchemaMigrationJob() {
    }

    /** Whether the process was started in migration mode. */
    public static boolean requested(String mode) {
        return mode != null && MIGRATE.equalsIgnoreCase(mode.trim());
    }

    /** Applies the pending migrations; returns the process exit code (0 on success). */
    public static int run(String[] args) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(MigrationOnly.class)
                .web(WebApplicationType.NONE)
                // The database may still be starting (a fresh cluster): retry the first
                // connection for a while instead of failing the Job at once. Overridable.
                .properties("spring.datasource.hikari.initialization-fail-timeout=180000")
                // Command-line arguments win over the environment: migration mode always migrates.
                .run(withArgs(args, "--spring.flyway.enabled=true", "--spring.main.banner-mode=off"))) {
            return 0;
        }
    }

    private static String[] withArgs(String[] args, String... extra) {
        String[] all = new String[args.length + extra.length];
        System.arraycopy(args, 0, all, 0, args.length);
        System.arraycopy(extra, 0, all, args.length, extra.length);
        return all;
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
    static class MigrationOnly {
    }
}
