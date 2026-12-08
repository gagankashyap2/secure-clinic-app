package io.github.gagankashyap2.clinic.record;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gagankashyap2.clinic.TestClinicalCrypto;
import java.security.SecureRandom;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClinicalRecordCryptoTest {

    @Test
    void encryptsFieldsSeparatelyAndRejectsChangedAuthenticatedContext() {
        ClinicalRecordCrypto crypto = new ClinicalRecordCrypto(1, TestClinicalCrypto.keyBytes(), new SecureRandom());
        UUID recordId = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        var envelope = crypto.encrypt(recordId, patientId, Map.of(
                "content", "synthetic note",
                "diagnosis", "synthetic diagnosis"));

        assertThat(crypto.decrypt(recordId, patientId, envelope))
                .containsEntry("content", "synthetic note")
                .containsEntry("diagnosis", "synthetic diagnosis");
        assertThat(envelope.fields().get("content").nonce())
                .isNotEqualTo(envelope.fields().get("diagnosis").nonce());

        assertRejected(crypto, UUID.randomUUID(), patientId, envelope);
        assertRejected(crypto, recordId, UUID.randomUUID(), envelope);

        var wrongVersion = new ClinicalRecordCrypto.Envelope(2, envelope.wrappedDekNonce(),
                envelope.wrappedDekCiphertext(), envelope.fields());
        assertRejected(crypto, recordId, patientId, wrongVersion);

        var wrongField = new ClinicalRecordCrypto.Envelope(envelope.keyVersion(), envelope.wrappedDekNonce(),
                envelope.wrappedDekCiphertext(), Map.of("moved-field", envelope.fields().get("content")));
        assertRejected(crypto, recordId, patientId, wrongField);

        byte[] ciphertext = envelope.fields().get("content").ciphertext();
        ciphertext[0] ^= 1;
        var changedCiphertext = new ClinicalRecordCrypto.Envelope(envelope.keyVersion(),
                envelope.wrappedDekNonce(), envelope.wrappedDekCiphertext(),
                Map.of("content", new ClinicalRecordCrypto.EncryptedField(
                        envelope.fields().get("content").nonce(), ciphertext)));
        assertRejected(crypto, recordId, patientId, changedCiphertext);
    }

    @Test
    void oldRecordsDecryptAndRotateToTheActiveVersion() {
        Map<Integer, byte[]> keys = TestClinicalCrypto.keyBytes();
        ClinicalRecordCrypto old = new ClinicalRecordCrypto(1, keys, new SecureRandom());
        ClinicalRecordCrypto current = new ClinicalRecordCrypto(2, keys, new SecureRandom());
        UUID recordId = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        var original = old.encrypt(recordId, patientId, Map.of("content", "synthetic old record"));

        assertThat(current.decrypt(recordId, patientId, original))
                .containsEntry("content", "synthetic old record");
        var rotated = current.rotate(recordId, patientId, original);

        assertThat(rotated.keyVersion()).isEqualTo(2);
        assertThat(current.decrypt(recordId, patientId, rotated))
                .containsEntry("content", "synthetic old record");
        assertThat(new ClinicalRecordCrypto(2, Map.of(2, keys.get(2)), new SecureRandom())
                        .decrypt(recordId, patientId, rotated))
                .containsEntry("content", "synthetic old record");
        assertRejected(new ClinicalRecordCrypto(2, Map.of(2, keys.get(2)), new SecureRandom()),
                recordId, patientId, original);
    }

    @Test
    void activeKekMustBeConfigured() {
        assertThatThrownBy(() -> new ClinicalRecordCrypto(
                        2, Map.of(1, TestClinicalCrypto.keyBytes().get(1)), new SecureRandom()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The active clinical KEK is not configured");
    }

    private static void assertRejected(ClinicalRecordCrypto crypto, UUID recordId, UUID patientId,
            ClinicalRecordCrypto.Envelope envelope) {
        assertThatThrownBy(() -> crypto.decrypt(recordId, patientId, envelope))
                .isInstanceOf(ClinicalRecordCryptoException.class);
    }
}
