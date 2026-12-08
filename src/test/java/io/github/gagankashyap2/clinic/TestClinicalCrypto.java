package io.github.gagankashyap2.clinic;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Generated in-memory KEKs for tests; no production key material is checked in. */
public final class TestClinicalCrypto {

    private static final byte[] VERSION_ONE = randomKey();
    private static final byte[] VERSION_TWO = randomKey();
    private static final String VERSION_ONE_KEY = Base64.getEncoder().encodeToString(VERSION_ONE);
    private static final String VERSION_TWO_KEY = Base64.getEncoder().encodeToString(VERSION_TWO);

    private TestClinicalCrypto() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("clinic.crypto.active-version", () -> "1");
        registry.add("clinic.crypto.keys-json", () -> "{\"1\":\"" + VERSION_ONE_KEY + "\"}");
    }

    public static void registerVersionTwo(DynamicPropertyRegistry registry) {
        registry.add("clinic.crypto.active-version", () -> "2");
        registry.add("clinic.crypto.keys-json",
                () -> "{\"1\":\"" + VERSION_ONE_KEY + "\",\"2\":\"" + VERSION_TWO_KEY + "\"}");
    }

    public static Map<Integer, byte[]> keyBytes() {
        return Map.of(1, VERSION_ONE.clone(), 2, VERSION_TWO.clone());
    }

    public static String encodedVersionOneKey() {
        return VERSION_ONE_KEY;
    }

    public static String encodedVersionTwoKey() {
        return VERSION_TWO_KEY;
    }

    private static byte[] randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }
}
