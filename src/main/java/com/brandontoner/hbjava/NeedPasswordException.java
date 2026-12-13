package com.brandontoner.hbjava;

/**
 * The archive is client-side encrypted and no decryption support was supplied.
 *
 * <p>Encryption support is not implemented yet in hbjava (see RESUME.md); opening
 * an encrypted archive raises this instead of silently returning unreadable data.
 */
public class NeedPasswordException extends HbkException {
    public NeedPasswordException(String message) {
        super(message);
    }

    public NeedPasswordException(String message, Throwable cause) {
        super(message, cause);
    }
}