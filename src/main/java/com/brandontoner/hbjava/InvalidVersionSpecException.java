package com.brandontoner.hbjava;

/**
 * A version selector that is neither a version number nor '@' plus a date: a typo,
 * not a missing backup.
 */
public class InvalidVersionSpecException extends HbkException {
    public InvalidVersionSpecException(String message) {
        super(message);
    }
}