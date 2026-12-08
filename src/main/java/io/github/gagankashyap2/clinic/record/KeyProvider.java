package io.github.gagankashyap2.clinic.record;

import java.util.Set;

/**
 * The only access to the key-encryption keys (ADR 0002). The keys never leave an implementation: it
 * wraps and unwraps with them, and rejects a wrapped key whose authenticated data differs.
 */
interface KeyProvider {

    /** The version that wraps the keys of new records. */
    int activeVersion();

    /** Every configured version, the active one included. */
    Set<Integer> versions();

    EncryptedField wrap(int version, byte[] key, byte[] aad);

    byte[] unwrap(int version, EncryptedField wrapped, byte[] aad);
}
