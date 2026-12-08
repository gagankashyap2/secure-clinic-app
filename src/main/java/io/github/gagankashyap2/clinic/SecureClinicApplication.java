package io.github.gagankashyap2.clinic;

import io.github.gagankashyap2.clinic.audit.ReanchorCommand;
import io.github.gagankashyap2.clinic.database.MigrateCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class SecureClinicApplication {

    public static void main(String[] args) {
        switch (args.length > 0 ? args[0] : "") {
            case "migrate" -> runOnce(MigrateCommand.class, args);
            case "reanchor" -> runOnce(ReanchorCommand.class, args);
            default -> SpringApplication.run(SecureClinicApplication.class, args);
        }
    }

    /** An operator command: no web server and none of the application's own beans. */
    private static void runOnce(Class<?> command, String[] args) {
        SpringApplication application = new SpringApplication(command);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.run(args).close();
    }
}
