package io.github.gagankashyap2.clinic.database;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;

/** {@code migrate}: the one-shot step that holds the owner's password, so that the application need not. */
public class MigrateCommand implements ApplicationRunner {

    private final Environment environment;

    MigrateCommand(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        DatabaseMigrator.migrate(environment.getRequiredProperty("spring.datasource.url"),
                environment.getRequiredProperty("DB_OWNER_USERNAME"),
                environment.getRequiredProperty("DB_OWNER_PASSWORD"),
                environment.getRequiredProperty("DB_RUNTIME_PASSWORD"));
    }
}
