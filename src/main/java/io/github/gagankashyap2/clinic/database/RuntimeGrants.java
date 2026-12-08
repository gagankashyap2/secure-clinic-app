package io.github.gagankashyap2.clinic.database;

import java.util.List;
import java.util.Set;

/**
 * Everything the application's database role may do, table by table. A row lock (FOR SHARE or FOR
 * UPDATE) needs UPDATE on at least one column. Tables not listed here get nothing.
 */
final class RuntimeGrants {

    static final String ROLE = "clinic_runtime";

    private static final List<String> WRAPPED_KEY =
            List.of("key_version", "wrapped_dek_nonce", "wrapped_dek_ciphertext");

    record Table(String name, Set<String> privileges, List<String> updatableColumns) {
    }

    static final List<Table> TABLES = List.of(
            new Table("slot", Set.of("SELECT", "INSERT"), List.of("status")),
            new Table("booking", Set.of("SELECT", "INSERT"), List.of("status", "version")),
            // Key rotation replaces the wrapped data key and nothing else.
            new Table("notes", Set.of("SELECT", "INSERT"), WRAPPED_KEY),
            new Table("prescriptions", Set.of("SELECT", "INSERT"), WRAPPED_KEY),
            new Table("break_glass", Set.of("SELECT", "INSERT"), WRAPPED_KEY),
            new Table("attachments", Set.of("SELECT", "INSERT"), WRAPPED_KEY),
            new Table("clinical_key_check", Set.of("SELECT", "INSERT"), List.of()),
            // The column is there for the share lock a doctor's read takes.
            new Table("consent", Set.of("SELECT", "INSERT", "DELETE"), List.of("granted_at")),
            new Table("audit_log", Set.of("SELECT", "INSERT"), List.of()));

    private RuntimeGrants() {
    }
}
