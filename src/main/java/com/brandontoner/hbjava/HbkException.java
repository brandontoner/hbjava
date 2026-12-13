package com.brandontoner.hbjava;

import java.io.IOException;

/**
 * Base class for every error hbjava raises. All are checked: a recovery-oriented
 * library should make its failure modes impossible to ignore.
 */
public class HbkException extends IOException {
    public HbkException(String message) {
        super(message);
    }

    public HbkException(String message, Throwable cause) {
        super(message, cause);
    }
}