package io.github.gagankashyap2.clinic.database;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.postgresql.util.PasswordUtil;

/**
 * Run by the schema owner, never by the application: migrates the schema, creates or updates the
 * runtime role and sets its grants. Safe to repeat, and works on an existing database.
 */
public final class DatabaseMigrator {

    private DatabaseMigrator() {
    }

    public static void migrate(String url, String owner, String ownerPassword, String runtimePassword) {
        if (runtimePassword == null || runtimePassword.isBlank()) {
            throw new IllegalStateException("DB_RUNTIME_PASSWORD is not set");
        }
        if (RuntimeGrants.ROLE.equals(owner)) {
            throw new IllegalStateException("The schema owner must not be the runtime role");
        }
        Flyway.configure().dataSource(url, owner, ownerPassword).load().migrate();
        try (Connection connection = DriverManager.getConnection(url, owner, ownerPassword)) {
            connection.setAutoCommit(false);
            grant(connection, runtimePassword);
            connection.commit();
        } catch (SQLException failure) {
            // The state only: nothing that could repeat the password.
            throw new IllegalStateException("The runtime role could not be set up, SQL state "
                    + failure.getSQLState());
        }
    }

    /** One transaction, so a running application never sees the grants half set. */
    private static void grant(Connection connection, String runtimePassword) throws SQLException {
        String role = RuntimeGrants.ROLE;
        List<String> statements = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet existing = statement.executeQuery("select 1 from pg_roles where rolname = '" + role + "'")) {
            if (!existing.next()) {
                statements.add("create role " + role);
            }
        }
        // The server gets a SCRAM verifier, never the password, which its log could otherwise show.
        // Utility statements take no parameters, so the server quotes the verifier.
        try (PreparedStatement quote = connection.prepareStatement(
                "select format('alter role " + role + " login password %L', ?::text), "
                        + "format('revoke temporary on database %I from public', current_database()), "
                        + "format('grant connect on database %I to " + role + "', current_database())")) {
            quote.setString(1, PasswordUtil.encodeScramSha256(runtimePassword.toCharArray()));
            try (ResultSet quoted = quote.executeQuery()) {
                quoted.next();
                statements.add(quoted.getString(1));
                statements.add(quoted.getString(2));
                statements.add(quoted.getString(3));
            }
        }
        statements.add("revoke create on schema public from public");
        statements.add("grant usage on schema public to " + role);
        statements.add("revoke all on all tables in schema public from " + role);
        statements.add("revoke all on all sequences in schema public from " + role);
        for (RuntimeGrants.Table table : RuntimeGrants.TABLES) {
            statements.add("grant " + String.join(", ", table.privileges()) + " on " + table.name() + " to " + role);
            if (!table.updatableColumns().isEmpty()) {
                statements.add("grant update (" + String.join(", ", table.updatableColumns()) + ") on "
                        + table.name() + " to " + role);
            }
        }
        try (Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }
}
