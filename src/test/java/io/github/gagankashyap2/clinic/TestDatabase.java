package io.github.gagankashyap2.clinic;

import io.github.gagankashyap2.clinic.database.DatabaseMigrator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;

/**
 * One real PostgreSQL for the whole test run, using the image the compose file runs. As in the compose
 * stack, the owner migrates and the application connects as the restricted runtime role. Each database
 * has its own audit head file.
 */
public final class TestDatabase {

    private static final String RUNTIME_PASSWORD = "test-" + UUID.randomUUID();
    private static final Path HEADS = Path.of("target", "audit-heads", UUID.randomUUID().toString());

    // Not tied to a Spring context; Testcontainers removes it when the JVM exits.
    private static final PostgreSQLContainer POSTGRES = start();

    private static boolean sharedIsMigrated;

    private TestDatabase() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        register(registry, shared());
    }

    /**
     * A database of its own on the same server, for tests that store records or use other keys: the
     * application refuses to start on records whose keys it does not have.
     */
    public static void registerNew(DynamicPropertyRegistry registry) {
        register(registry, newDatabase());
    }

    private static void register(DynamicPropertyRegistry registry, String url) {
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", TestDatabase::username);
        registry.add("spring.datasource.password", TestDatabase::password);
        registry.add("clinic.audit.head-file", () -> headFile(url).toString());
    }

    /** The JDBC URL of a new, migrated database. */
    public static String newDatabase() {
        String url = emptyDatabase();
        migrate(url);
        return url;
    }

    /** The JDBC URL of a new database that nothing has migrated yet. */
    public static String emptyDatabase() {
        String name = "test_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("create database " + name);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + name);
    }

    public static void migrate(String url) {
        DatabaseMigrator.migrate(url, ownerUsername(), ownerPassword(), RUNTIME_PASSWORD);
    }

    /** The application's restricted role. */
    public static String username() {
        return "clinic_runtime";
    }

    public static String password() {
        return RUNTIME_PASSWORD;
    }

    public static String ownerUsername() {
        return POSTGRES.getUsername();
    }

    public static String ownerPassword() {
        return POSTGRES.getPassword();
    }

    /** For what the application may not do: clearing tables, tampering, locks and other sessions. */
    public static DataSource ownerDataSource(String url) {
        return new DriverManagerDataSource(url, ownerUsername(), ownerPassword());
    }

    public static JdbcClient owner(String url) {
        return JdbcClient.create(ownerDataSource(url));
    }

    /** What the database server has logged. */
    public static String serverLog() {
        return POSTGRES.getLogs();
    }

    public static Path headFile(String url) {
        return HEADS.resolve(url.substring(url.lastIndexOf('/') + 1).replaceAll("\\?.*", "")).resolve("head")
                .toAbsolutePath();
    }

    private static synchronized String shared() {
        if (!sharedIsMigrated) {
            migrate(POSTGRES.getJdbcUrl());
            sharedIsMigrated = true;
        }
        return POSTGRES.getJdbcUrl();
    }

    private static PostgreSQLContainer start() {
        try {
            Map<String, Map<String, Map<String, Object>>> compose =
                    new Yaml().load(Files.readString(Path.of("docker-compose.yml")));
            String image = (String) compose.get("services").get("db").get("image");
            PostgreSQLContainer postgres = new PostgreSQLContainer(
                    DockerImageName.parse(image).asCompatibleSubstituteFor("postgres"));
            // Spring keeps up to 32 test contexts, each with a pool of 10. The runtime role is not a superuser,
            // so it cannot use the reserved slots either.
            postgres.withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=500");
            postgres.start();
            return postgres;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
