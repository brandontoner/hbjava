package com.brandontoner.hbjava;

/**
 * The archive's own checksums disagree with the data: a bucket index CRC32 mismatch,
 * a chunk whose decodings none of which match its recorded MD5, a truncated record,
 * a rebuilt file whose size does not match its database row, a chunk-list pointer that
 * references a file_chunk shard the archive does not have, or a chunk_index record that
 * decodes to a bucket directory the archive does not have (damaged metadata).
 *
 * <p>Every chunk in a Hyper Backup archive is self-checking (MD5 over the
 * decompressed bytes, CRC32 over the index record), so this exception means the
 * data is damaged or the archive was written by something hbjava misreads - never
 * a silent wrong answer.
 */
public class CorruptDataException extends HbkException {
    public CorruptDataException(String message) {
        super(message);
    }

    public CorruptDataException(String message, Throwable cause) {
        super(message, cause);
    }
}