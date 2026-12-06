package com.abada.engine;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.abada.engine.identity.IdentityProperties;
import com.abada.engine.lifecycle.SchemaMigrationJob;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(IdentityProperties.class)
public class AbadaEngineApplication {

    public static void main(String[] args) {
        // ABADA_MODE=migrate: apply the schema migrations and exit (Helm migration Job).
        if (SchemaMigrationJob.requested(System.getenv(SchemaMigrationJob.MODE_VARIABLE))) {
            System.exit(SchemaMigrationJob.run(args));
        }
        SpringApplication.run(AbadaEngineApplication.class, args);
    }

}
