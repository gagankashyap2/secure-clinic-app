package io.github.gagankashyap2.clinic.record;

/** An AES-GCM nonce with its ciphertext: an encrypted field or a wrapped key. */
record EncryptedField(byte[] nonce, byte[] ciphertext) {

    EncryptedField {
        nonce = nonce.clone();
        ciphertext = ciphertext.clone();
    }

    @Override
    public byte[] nonce() {
        return nonce.clone();
    }

    @Override
    public byte[] ciphertext() {
        return ciphertext.clone();
    }
}
