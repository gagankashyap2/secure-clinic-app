package io.github.gagankashyap2.clinic.record;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

final class ClinicalRecordCrypto {

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int KEK_BYTES = 32;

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

    record Envelope(int keyVersion, byte[] wrappedDekNonce, byte[] wrappedDekCiphertext,
            Map<String, EncryptedField> fields) {

        Envelope {
            wrappedDekNonce = wrappedDekNonce.clone();
            wrappedDekCiphertext = wrappedDekCiphertext.clone();
            fields = Map.copyOf(fields);
        }

        @Override
        public byte[] wrappedDekNonce() {
            return wrappedDekNonce.clone();
        }

        @Override
        public byte[] wrappedDekCiphertext() {
            return wrappedDekCiphertext.clone();
        }
    }

    private final int activeVersion;
    private final Map<Integer, SecretKey> keks;
    private final SecureRandom random;

    ClinicalRecordCrypto(int activeVersion, Map<Integer, byte[]> keyBytes, SecureRandom random) {
        if (activeVersion < 1 || !keyBytes.containsKey(activeVersion)) {
            throw new IllegalStateException("The active clinical KEK is not configured");
        }
        Map<Integer, SecretKey> loaded = new HashMap<>();
        for (var entry : keyBytes.entrySet()) {
            if (entry.getKey() < 1 || entry.getValue().length != KEK_BYTES) {
                throw new IllegalStateException("Clinical KEKs must be 32-byte keys with positive versions");
            }
            loaded.put(entry.getKey(), new SecretKeySpec(entry.getValue(), "AES"));
        }
        this.activeVersion = activeVersion;
        this.keks = Map.copyOf(loaded);
        this.random = random;
    }

    static ClinicalRecordCrypto configured(int activeVersion, String keysJson, JsonMapper json) {
        if (keysJson == null || keysJson.isBlank()) {
            throw new IllegalStateException("Clinical KEK keyring is not configured");
        }
        Map<String, String> encodedKeys;
        try {
            encodedKeys = json.readValue(keysJson, new TypeReference<>() {});
        } catch (JacksonException invalidKeyring) {
            throw new IllegalStateException("Clinical KEK keyring is invalid");
        }
        if (encodedKeys == null || encodedKeys.isEmpty()) {
            throw new IllegalStateException("Clinical KEK keyring is invalid");
        }
        Map<Integer, byte[]> keyBytes = new HashMap<>();
        try {
            for (var entry : encodedKeys.entrySet()) {
                int version = Integer.parseInt(entry.getKey());
                if (version < 1 || entry.getValue() == null) {
                    throw new IllegalArgumentException();
                }
                byte[] key = Base64.getDecoder().decode(entry.getValue());
                if (keyBytes.putIfAbsent(version, key) != null) {
                    Arrays.fill(key, (byte) 0);
                    throw new IllegalArgumentException();
                }
            }
            return new ClinicalRecordCrypto(activeVersion, keyBytes, new SecureRandom());
        } catch (IllegalArgumentException invalidKeyring) {
            throw new IllegalStateException("Clinical KEK keyring is invalid");
        } finally {
            keyBytes.values().forEach(key -> Arrays.fill(key, (byte) 0));
        }
    }

    int activeVersion() {
        return activeVersion;
    }

    Envelope encrypt(UUID recordId, UUID patientId, Map<String, String> fields) {
        try {
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256, random);
            byte[] dekBytes = generator.generateKey().getEncoded();
            try {
                SecretKey dek = new SecretKeySpec(dekBytes, "AES");
                Map<String, EncryptedField> encrypted = new HashMap<>();
                for (var entry : fields.entrySet()) {
                    byte[] plaintext = entry.getValue().getBytes(StandardCharsets.UTF_8);
                    try {
                        encrypted.put(entry.getKey(), encryptField(dek,
                                aad(recordId, patientId, activeVersion, entry.getKey()), plaintext));
                    } finally {
                        Arrays.fill(plaintext, (byte) 0);
                    }
                }
                return wrap(recordId, patientId, activeVersion, dek, encrypted);
            } finally {
                Arrays.fill(dekBytes, (byte) 0);
            }
        } catch (GeneralSecurityException failure) {
            throw new ClinicalRecordCryptoException();
        }
    }

    Map<String, String> decrypt(UUID recordId, UUID patientId, Envelope envelope) {
        SecretKey dek = unwrap(recordId, patientId, envelope);
        Map<String, String> values = new HashMap<>();
        try {
            for (var entry : envelope.fields().entrySet()) {
                byte[] plaintext = decryptField(dek,
                        aad(recordId, patientId, envelope.keyVersion(), entry.getKey()), entry.getValue());
                values.put(entry.getKey(), new String(plaintext, StandardCharsets.UTF_8));
                Arrays.fill(plaintext, (byte) 0);
            }
            return Map.copyOf(values);
        } catch (GeneralSecurityException failure) {
            throw new ClinicalRecordCryptoException();
        }
    }

    Envelope rotate(UUID recordId, UUID patientId, Envelope oldEnvelope) {
        if (oldEnvelope.keyVersion() == activeVersion) {
            return oldEnvelope;
        }
        if (oldEnvelope.keyVersion() > activeVersion) {
            throw new ClinicalRecordCryptoException();
        }
        SecretKey dek = unwrap(recordId, patientId, oldEnvelope);
        try {
            Map<String, EncryptedField> fields = new HashMap<>();
            for (var entry : oldEnvelope.fields().entrySet()) {
                byte[] plaintext = decryptField(dek,
                        aad(recordId, patientId, oldEnvelope.keyVersion(), entry.getKey()), entry.getValue());
                try {
                    fields.put(entry.getKey(), encryptField(dek,
                            aad(recordId, patientId, activeVersion, entry.getKey()), plaintext));
                } finally {
                    Arrays.fill(plaintext, (byte) 0);
                }
            }
            return wrap(recordId, patientId, activeVersion, dek, fields);
        } catch (GeneralSecurityException failure) {
            throw new ClinicalRecordCryptoException();
        }
    }

    private Envelope wrap(UUID recordId, UUID patientId, int version, SecretKey dek,
            Map<String, EncryptedField> fields) throws GeneralSecurityException {
        byte[] dekBytes = dek.getEncoded();
        try {
            EncryptedField wrapped = encryptField(kek(version), aad(recordId, patientId, version, "dek"), dekBytes);
            return new Envelope(version, wrapped.nonce(), wrapped.ciphertext(), fields);
        } finally {
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    private SecretKey unwrap(UUID recordId, UUID patientId, Envelope envelope) {
        EncryptedField wrapped = new EncryptedField(envelope.wrappedDekNonce(), envelope.wrappedDekCiphertext());
        try {
            byte[] dekBytes = decryptField(kek(envelope.keyVersion()),
                    aad(recordId, patientId, envelope.keyVersion(), "dek"), wrapped);
            try {
                if (dekBytes.length != KEK_BYTES) {
                    throw new ClinicalRecordCryptoException();
                }
                return new SecretKeySpec(dekBytes, "AES");
            } finally {
                Arrays.fill(dekBytes, (byte) 0);
            }
        } catch (GeneralSecurityException failure) {
            throw new ClinicalRecordCryptoException();
        }
    }

    private SecretKey kek(int version) {
        SecretKey key = keks.get(version);
        if (key == null) {
            throw new ClinicalRecordCryptoException();
        }
        return key;
    }

    private EncryptedField encryptField(SecretKey key, byte[] aad, byte[] plaintext)
            throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(aad);
        return new EncryptedField(nonce, cipher.doFinal(plaintext));
    }

    private static byte[] decryptField(SecretKey key, byte[] aad, EncryptedField encrypted)
            throws GeneralSecurityException {
        byte[] nonce = encrypted.nonce();
        byte[] ciphertext = encrypted.ciphertext();
        if (nonce.length != NONCE_BYTES || ciphertext.length < TAG_BITS / 8) {
            throw new ClinicalRecordCryptoException();
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(ciphertext);
    }

    private static byte[] aad(UUID recordId, UUID patientId, int version, String field) {
        return ("clinic-record:v1\n" + recordId + "\n" + patientId + "\n" + version + "\n" + field)
                .getBytes(StandardCharsets.UTF_8);
    }
}
