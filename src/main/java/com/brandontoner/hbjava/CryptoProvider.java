package com.brandontoner.hbjava;

import java.io.IOException;

/**
 * Pluggable decryption for client-side encrypted archives (Phase 2 - not implemented yet).
 *
 * <p>Encrypted Hyper Backup archives store every chunk payload as an AES-256-CBC sealed box under
 * a per-version data key, and every filename as AES-256-CBC under a task key derived from the
 * archive password (Argon2i over the password + the task config's unikey, then libsodium sealed
 * boxes). hbkit implements this with PyNaCl; hbjava will implement it against a Java crypto
 * library (or a JNI binding) behind this interface, so the core reader never changes when
 * encryption lands.
 *
 * <p>Implementations must be deterministic per key index and thread-safe for the same reasons the
 * rest of hbjava is single-threaded: one archive instance, one thread.
 */
public interface CryptoProvider {

    /**
     * Decrypt one chunk payload (still compressed; the caller decodes it afterwards).
     *
     * @param ciphertext the sealed-box ciphertext as stored in the bucket
     * @param keyIndex   which per-version data key to use; the reader tries indices until one
     *                   produces data matching the chunk's recorded MD5
     */
    byte[] decryptChunk(byte[] ciphertext, int keyIndex) throws IOException;

    /**
     * Decrypt one stored filename component (base64 with {@code /} replaced by {@code _} on disk)
     * to its UTF-8 plaintext. Implementations should keep the offending row when decryption fails
     * (hbkit flags it {@code <undecryptable:...>}) rather than aborting the whole walk.
     */
    String decryptName(String stored) throws IOException;

    /** How many per-version data keys are available (one row per version in {@code Pool/vkey.db}). */
    int keyCount();
}