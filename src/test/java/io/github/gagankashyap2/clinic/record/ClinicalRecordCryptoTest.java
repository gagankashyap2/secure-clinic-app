package io.github.gagankashyap2.clinic.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ClinicalRecordCryptoTest {

    private final ClinicalRecordCrypto crypto = crypto(1, TestClinicalCrypto.keyBytes());
    private final UUID recordId = UUID.randomUUID();
    private final UUID patientId = UUID.randomUUID();

    @Test
    void fieldsRoundTripAndEveryEncryptionUsesAFreshNonce() {
        Map<String, String> fields = Map.of("medication", "same", "dose", "same", "instructions", "same");
        List<String> nonces = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            var envelope = crypto.encrypt(RecordType.PRESCRIPTION, recordId, patientId, fields);
            assertThat(crypto.decrypt(RecordType.PRESCRIPTION, recordId, patientId, envelope)).isEqualTo(fields);
            nonces.add(hex(envelope.wrappedDek().nonce()));
            envelope.fields().values().forEach(field -> nonces.add(hex(field.nonce())));
            nonces.add(hex(crypto.rewrap(RecordType.PRESCRIPTION, recordId, patientId, 1,
                    envelope.wrappedDek()).nonce()));
        }

        assertThat(nonces).hasSize(250).doesNotHaveDuplicates();
    }

    @Test
    void wrappedDekRejectsAnotherTypeRecordPatientOrVersion() {
        // Both versions hold the same key, so only the authenticated version can tell them apart.
        byte[] key = TestClinicalCrypto.keyBytes().get(1);
        ClinicalRecordCrypto same = crypto(1, Map.of(1, key, 2, key));
        EncryptedField dek = same.encrypt(RecordType.NOTE, recordId, patientId, Map.of("content", "synthetic"))
                .wrappedDek();

        assertThat(same.unwrapDek(RecordType.NOTE, recordId, patientId, 1, dek)).isNotNull();
        assertRejected(() -> same.unwrapDek(RecordType.PRESCRIPTION, recordId, patientId, 1, dek));
        assertRejected(() -> same.unwrapDek(RecordType.NOTE, UUID.randomUUID(), patientId, 1, dek));
        assertRejected(() -> same.unwrapDek(RecordType.NOTE, recordId, UUID.randomUUID(), 1, dek));
        assertRejected(() -> same.unwrapDek(RecordType.NOTE, recordId, patientId, 2, dek));
    }

    /** With the right DEK in hand, the field layer still refuses a moved field. */
    @Test
    void fieldRejectsAnotherTypeRecordPatientOrName() {
        var envelope = crypto.encrypt(RecordType.NOTE, recordId, patientId, Map.of("content", "synthetic"));
        SecretKey dek = crypto.unwrapDek(RecordType.NOTE, recordId, patientId, 1, envelope.wrappedDek());
        EncryptedField field = envelope.fields().get("content");

        assertThat(crypto.decryptField(dek, RecordType.NOTE, recordId, patientId, "content", field))
                .isEqualTo("synthetic");
        assertRejected(() -> crypto.decryptField(
                dek, RecordType.PRESCRIPTION, recordId, patientId, "content", field));
        assertRejected(() -> crypto.decryptField(
                dek, RecordType.NOTE, UUID.randomUUID(), patientId, "content", field));
        assertRejected(() -> crypto.decryptField(
                dek, RecordType.NOTE, recordId, UUID.randomUUID(), "content", field));
        assertRejected(() -> crypto.decryptField(dek, RecordType.NOTE, recordId, patientId, "dose", field));
    }

    @Test
    void changedCiphertextIsRejected() {
        var envelope = crypto.encrypt(RecordType.NOTE, recordId, patientId, Map.of("content", "synthetic"));
        byte[] ciphertext = envelope.fields().get("content").ciphertext();
        ciphertext[0] ^= 1;
        var changed = new ClinicalRecordCrypto.Envelope(envelope.keyVersion(), envelope.wrappedDek(),
                Map.of("content", new EncryptedField(envelope.fields().get("content").nonce(), ciphertext)));

        assertRejected(() -> crypto.decrypt(RecordType.NOTE, recordId, patientId, changed));
    }

    @Test
    void rewrappingNeedsOnlyTheNewKekAfterwards() {
        Map<Integer, byte[]> keys = TestClinicalCrypto.keyBytes();
        var original = crypto.encrypt(RecordType.NOTE, recordId, patientId, Map.of("content", "synthetic old"));
        EncryptedField dek = crypto(2, keys)
                .rewrap(RecordType.NOTE, recordId, patientId, 1, original.wrappedDek());
        var rotated = new ClinicalRecordCrypto.Envelope(2, dek, original.fields());
        ClinicalRecordCrypto newKeyOnly = crypto(2, Map.of(2, keys.get(2)));

        assertThat(newKeyOnly.decrypt(RecordType.NOTE, recordId, patientId, rotated))
                .containsEntry("content", "synthetic old");
        assertRejected(() -> newKeyOnly.decrypt(RecordType.NOTE, recordId, patientId, original));
    }

    @Test
    void unusableKeyringsAreRefusedWithoutQuotingThem() {
        String key = TestClinicalCrypto.encodedVersionOneKey();
        JsonMapper json = JsonMapper.builder().build();

        assertThatThrownBy(() -> EnvironmentKeyProvider.fromJson(2, "{\"1\":\"" + key + "\"}", json))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The active clinical KEK is not configured");
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        for (String keyring : new String[] {"", "{}", "{\"1\": " + key, "{\"one\":\"" + key + "\"}",
                "{\"1\":\"" + key + "!\"}", "{\"1\":\"" + shortKey + "\"}",
                "{\"1\":\"" + key + "\",\"1\":\"" + key + "\"}"}) {
            assertThatThrownBy(() -> EnvironmentKeyProvider.fromJson(1, keyring, json))
                    .isInstanceOf(IllegalStateException.class)
                    .hasNoCause()
                    .message()
                    .doesNotContain(key, shortKey);
        }
    }

    @Test
    void everyClinicalDtoHidesItsContents() {
        UUID id = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        Instant at = Instant.parse("2030-01-31T09:00:00Z");

        for (Object dto : List.of(
                new ClinicalRecordController.NewNote(id, other, "secret-content"),
                new ClinicalRecordController.NewPrescription(id, other, "secret-medication", "secret-dose",
                        "secret-instructions"),
                new ClinicalRecordService.CreatedRecord(id, at),
                new ClinicalRecordService.NoteView(id, at, "secret-content"),
                new ClinicalRecordService.PrescriptionView(id, at, "secret-medication", "secret-dose",
                        "secret-instructions"),
                new AttachmentService.AttachmentView(id, at, "secret-type", 2030),
                new AttachmentService.FileContent(id, FileType.PDF, "secret".getBytes()))) {
            assertThat(dto.toString()).doesNotContain("secret", id.toString(), other.toString(), "2030");
        }
    }

    // US-12: a file is bound to its record type, record and patient like any other field.
    @Test
    void aFileDecryptsOnlyAsThatAttachmentOfThatPatient() {
        ClinicalRecordCrypto crypto = crypto(1, TestClinicalCrypto.keyBytes());
        UUID id = UUID.randomUUID();
        UUID patient = UUID.randomUUID();
        byte[] content = "%PDF-synthetic".getBytes();

        var envelope = crypto.encryptContent(RecordType.ATTACHMENT, id, patient, content);

        assertThat(crypto.decryptContent(RecordType.ATTACHMENT, id, patient, envelope)).isEqualTo(content);
        assertRejected(() -> crypto.decryptContent(RecordType.NOTE, id, patient, envelope));
        assertRejected(() -> crypto.decryptContent(RecordType.ATTACHMENT, UUID.randomUUID(), patient, envelope));
        assertRejected(() -> crypto.decryptContent(RecordType.ATTACHMENT, id, UUID.randomUUID(), envelope));
        // The data key unwrapped for the right record still does not open the content as something else.
        var key = crypto.unwrapDek(RecordType.ATTACHMENT, id, patient, 1, envelope.wrappedDek());
        var field = envelope.fields().get(ClinicalRecordCrypto.CONTENT);
        for (RecordType other : List.of(RecordType.NOTE, RecordType.PRESCRIPTION)) {
            assertRejected(() -> crypto.decryptField(key, other, id, patient, "content", field));
        }
        assertRejected(() -> crypto.decryptField(key, RecordType.ATTACHMENT, UUID.randomUUID(), patient, "content",
                field));
        assertRejected(() -> crypto.decryptField(key, RecordType.ATTACHMENT, id, UUID.randomUUID(), "content", field));
    }

    private static ClinicalRecordCrypto crypto(int activeVersion, Map<Integer, byte[]> keys) {
        return new ClinicalRecordCrypto(new EnvironmentKeyProvider(activeVersion, keys), new SecureRandom());
    }

    private static void assertRejected(ThrowingCallable decryption) {
        assertThatThrownBy(decryption).isInstanceOf(ClinicalRecordCryptoException.class);
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
