package com.brandontoner.hbjava;

/**
 * The requested backup version does not exist, has no file lists in this archive,
 * or no version matches the requested date.
 */
public class VersionNotFoundException extends HbkException {
    public VersionNotFoundException(String message) {
        super(message);
    }
}