package io.github.gagankashyap2.clinic.record;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * Envelope encryption (ADR 0002): one data key (DEK) per record. A field is bound to its record type,
 * record, patient and name; the wrapped DEK to the record type, record, patient and key version.
 * Rotation therefore replaces the wrapped DEK only.
 */
final class ClinicalRecordCrypto {

    private static final int DEK_BYTES = 32;
    /** The one field of a record that is a file. */
    static final String CONTENT = "content";

    record Envelope(int keyVersion, EncryptedField wrappedDek, Map<String, EncryptedField> fields) {

        Envelope {
            fields = Map.copyOf(fields);
        }
    }

    private final KeyProvider keys;
    private final SecureRandom random;

    ClinicalRecordCrypto(KeyProvider keys, SecureRandom random) {
        this.keys = keys;
        this.random = random;
    }

    int activeVersion() {
        return keys.activeVersion();
    }

    Envelope encrypt(RecordType type, UUID recordId, UUID patientId, Map<String, String> fields) {
        Map<String, byte[]> plaintexts = new HashMap<>();
        fields.forEach((name, value) -> plaintexts.put(name, value.getBytes(StandardCharsets.UTF_8)));
        try {
            return seal(type, recordId, patientId, plaintexts);
        } finally {
            plaintexts.values().forEach(plaintext -> Arrays.fill(plaintext, (byte) 0));
        }
    }

    Envelope encryptContent(RecordType type, UUID recordId, UUID patientId, byte[] content) {
        return seal(type, recordId, patientId, Map.of(CONTENT, content));
    }

    /** The whole content, only after its tag has been verified. */
    byte[] decryptContent(RecordType type, UUID recordId, UUID patientId, Envelope envelope) {
        SecretKey dek = unwrapDek(type, recordId, patientId, envelope.keyVersion(), envelope.wrappedDek());
        return AesGcm.decrypt(dek, fieldAad(type, recordId, patientId, CONTENT), envelope.fields().get(CONTENT));
    }

    private Envelope seal(RecordType type, UUID recordId, UUID patientId, Map<String, byte[]> plaintexts) {
        byte[] dekBytes = new byte[DEK_BYTES];
        random.nextBytes(dekBytes);
        try {
            SecretKey dek = new SecretKeySpec(dekBytes, "AES");
            Map<String, EncryptedField> encrypted = new HashMap<>();
            for (var entry : plaintexts.entrySet()) {
                encrypted.put(entry.getKey(), AesGcm.encrypt(random, dek,
                        fieldAad(type, recordId, patientId, entry.getKey()), entry.getValue()));
            }
            int version = keys.activeVersion();
            return new Envelope(version,
                    keys.wrap(version, dekBytes, dekAad(type, recordId, patientId, version)), encrypted);
        } finally {
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    Map<String, String> decrypt(RecordType type, UUID recordId, UUID patientId, Envelope envelope) {
        SecretKey dek = unwrapDek(type, recordId, patientId, envelope.keyVersion(), envelope.wrappedDek());
        Map<String, String> values = new HashMap<>();
        for (var entry : envelope.fields().entrySet()) {
            values.put(entry.getKey(),
                    decryptField(dek, type, recordId, patientId, entry.getKey(), entry.getValue()));
        }
        return Map.copyOf(values);
    }

    /** The same DEK, wrapped by the active key version. The fields are not touched. */
    EncryptedField rewrap(RecordType type, UUID recordId, UUID patientId, int version, EncryptedField wrappedDek) {
        byte[] dekBytes = unwrapDek(type, recordId, patientId, version, wrappedDek).getEncoded();
        try {
            int active = keys.activeVersion();
            return keys.wrap(active, dekBytes, dekAad(type, recordId, patientId, active));
        } finally {
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    SecretKey unwrapDek(RecordType type, UUID recordId, UUID patientId, int version, EncryptedField wrappedDek) {
        byte[] dekBytes = keys.unwrap(version, wrappedDek, dekAad(type, recordId, patientId, version));
        try {
            if (dekBytes.length != DEK_BYTES) {
                throw new ClinicalRecordCryptoException();
            }
            return new SecretKeySpec(dekBytes, "AES");
        } finally {
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    String decryptField(SecretKey dek, RecordType type, UUID recordId, UUID patientId, String name,
            EncryptedField field) {
        byte[] plaintext = AesGcm.decrypt(dek, fieldAad(type, recordId, patientId, name), field);
        try {
            return new String(plaintext, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private static byte[] fieldAad(RecordType type, UUID recordId, UUID patientId, String name) {
        return aad("clinic-field:v1", type.name(), recordId.toString(), patientId.toString(), name);
    }

    private static byte[] dekAad(RecordType type, UUID recordId, UUID patientId, int version) {
        return aad("clinic-dek:v1", type.name(), recordId.toString(), patientId.toString(),
                Integer.toString(version));
    }

    private static byte[] aad(String... parts) {
        return String.join("\n", parts).getBytes(StandardCharsets.UTF_8);
    }
}
