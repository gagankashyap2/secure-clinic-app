package io.github.gagankashyap2.clinic.audit;

/** What an audit entry stores instead of the encrypted text it stands for. */
public final class Digests {

    private Digests() {
    }

    public static String of(byte[] nonce, byte[] ciphertext) {
        return AuditVerifier.digest(nonce, ciphertext);
    }
}
