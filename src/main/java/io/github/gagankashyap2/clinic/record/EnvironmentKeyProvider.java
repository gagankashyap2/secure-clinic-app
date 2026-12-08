package io.github.gagankashyap2.clinic.record;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Versioned key-encryption keys supplied through the environment. */
final class EnvironmentKeyProvider implements KeyProvider {

    private static final int KEK_BYTES = 32;

    private final int activeVersion;
    private final Map<Integer, SecretKey> keks;
    private final SecureRandom random = new SecureRandom();

    EnvironmentKeyProvider(int activeVersion, Map<Integer, byte[]> keyBytes) {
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
    }

    /** Failures carry no cause: parser and decoder messages can quote the keys. */
    static EnvironmentKeyProvider fromJson(int activeVersion, String keysJson, JsonMapper json) {
        if (keysJson == null || keysJson.isBlank()) {
            throw new IllegalStateException("Clinical KEK keyring is not configured");
        }
        Map<String, String> encodedKeys;
        try {
            // A repeated version would otherwise drop all but the last of its keys.
            encodedKeys = json.readerFor(new TypeReference<Map<String, String>>() {})
                    .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .readValue(keysJson);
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
            return new EnvironmentKeyProvider(activeVersion, keyBytes);
        } catch (IllegalArgumentException invalidKeyring) {
            throw new IllegalStateException("Clinical KEK keyring is invalid");
        } finally {
            keyBytes.values().forEach(key -> Arrays.fill(key, (byte) 0));
        }
    }

    @Override
    public int activeVersion() {
        return activeVersion;
    }

    @Override
    public Set<Integer> versions() {
        return keks.keySet();
    }

    @Override
    public EncryptedField wrap(int version, byte[] key, byte[] aad) {
        return AesGcm.encrypt(random, kek(version), aad, key);
    }

    @Override
    public byte[] unwrap(int version, EncryptedField wrapped, byte[] aad) {
        return AesGcm.decrypt(kek(version), aad, wrapped);
    }

    private SecretKey kek(int version) {
        SecretKey key = keks.get(version);
        if (key == null) {
            throw new ClinicalRecordCryptoException();
        }
        return key;
    }
}
