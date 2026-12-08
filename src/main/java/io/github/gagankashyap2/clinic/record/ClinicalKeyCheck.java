package io.github.gagankashyap2.clinic.record;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Stops startup, before any request is served, when a key-encryption key is missing or wrong. Each
 * version has a stored check value: a known text wrapped by the key first seen under that version.
 */
@Component
@Lazy(false)
@DependsOnDatabaseInitialization
class ClinicalKeyCheck {

    private static final byte[] CHECK_TEXT = "clinic-kek-check".getBytes(StandardCharsets.UTF_8);

    ClinicalKeyCheck(JdbcClient sql, KeyProvider keys) {
        verify(sql, keys);
    }

    static void verify(JdbcClient sql, KeyProvider keys) {
        // Records first: a check value is always stored before a record uses its version.
        Set<Integer> used = new HashSet<>(sql
                .sql("select key_version from notes union select key_version from prescriptions "
                        + "union select key_version from break_glass union select key_version from attachments")
                .query(Integer.class)
                .list());
        Set<Integer> checked = new HashSet<>(sql.sql("select key_version from clinical_key_check")
                .query(Integer.class)
                .list());
        if (!keys.versions().containsAll(used) || !checked.containsAll(used)) {
            throw new IllegalStateException("A clinical KEK used by stored records is missing or unverifiable");
        }
        for (int version : keys.versions()) {
            byte[] aad = ("clinic-kek-check:v1\n" + version).getBytes(StandardCharsets.UTF_8);
            EncryptedField own = keys.wrap(version, CHECK_TEXT, aad);
            // Instances starting at once: one row wins and every instance is checked against it.
            sql.sql("insert into clinical_key_check (key_version, nonce, ciphertext) "
                            + "values (:version, :nonce, :ciphertext) on conflict (key_version) do nothing")
                    .param("version", version)
                    .param("nonce", own.nonce())
                    .param("ciphertext", own.ciphertext())
                    .update();
            EncryptedField stored = sql
                    .sql("select nonce, ciphertext from clinical_key_check where key_version = :version")
                    .param("version", version)
                    .query((row, number) -> new EncryptedField(row.getBytes("nonce"), row.getBytes("ciphertext")))
                    .single();
            requireSameKey(keys, version, stored, aad);
        }
    }

    private static void requireSameKey(KeyProvider keys, int version, EncryptedField stored, byte[] aad) {
        try {
            if (MessageDigest.isEqual(keys.unwrap(version, stored, aad), CHECK_TEXT)) {
                return;
            }
        } catch (ClinicalRecordCryptoException wrongKey) {
            // Reported below.
        }
        throw new IllegalStateException("A configured clinical KEK does not match its stored check value");
    }
}
