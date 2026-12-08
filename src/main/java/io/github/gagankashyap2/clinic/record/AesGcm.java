package io.github.gagankashyap2.clinic.record;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** AES-256-GCM with a fresh random 96-bit nonce for every encryption. */
final class AesGcm {

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private AesGcm() {
    }

    static EncryptedField encrypt(SecureRandom random, SecretKey key, byte[] aad, byte[] plaintext) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            return new EncryptedField(nonce, cipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plaintext));
        } catch (GeneralSecurityException failure) {
            throw new ClinicalRecordCryptoException();
        }
    }

    static byte[] decrypt(SecretKey key, byte[] aad, EncryptedField encrypted) {
        byte[] nonce = encrypted.nonce();
        byte[] ciphertext = encrypted.ciphertext();
        if (nonce.length != NONCE_BYTES || ciphertext.length < TAG_BITS / 8) {
            throw new ClinicalRecordCryptoException();
        }
        try {
            return cipher(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(ciphertext);
        } catch (GeneralSecurityException failure) {
            throw new ClinicalRecordCryptoException();
        }
    }

    private static Cipher cipher(int mode, SecretKey key, byte[] nonce, byte[] aad) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(aad);
        return cipher;
    }
}
