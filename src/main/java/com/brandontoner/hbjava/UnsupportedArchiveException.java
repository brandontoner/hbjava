package com.brandontoner.hbjava;

/**
 * The archive uses a layout this reader does not implement. Never guess - a wrong
 * guess here means silently wrong bytes, which is the one outcome a recovery tool
 * must never produce.
 */
public class UnsupportedArchiveException extends HbkException {
    public UnsupportedArchiveException(String message) {
        super(message);
    }

    public UnsupportedArchiveException(String message, Throwable cause) {
        super(message, cause);
    }
}