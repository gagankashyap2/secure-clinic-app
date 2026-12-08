package io.github.gagankashyap2.clinic.record;

public final class ClinicalRecordCryptoException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    ClinicalRecordCryptoException() {
        super("Clinical record could not be processed");
    }
}
