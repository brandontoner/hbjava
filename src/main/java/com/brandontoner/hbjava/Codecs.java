package com.brandontoner.hbjava;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

/**
 * Chunk payload decoding. Hyper Backup chunks are stored as raw LZ4 blocks (or zlib streams, or
 * stored uncompressed when the task disables compression); each chunk's recorded MD5 is over the
 * <em>decompressed</em> bytes, so the reader tries each codec in turn and keeps the first decoding
 * that verifies. Never guess: if no decoding matches, the data is corrupt and the caller hears
 * about it.
 */
final class Codecs {

    private static final LZ4SafeDecompressor LZ4 = LZ4Factory.fastestInstance().safeDecompressor();

    private Codecs() {
    }

    /**
     * Decode {@code raw} (the compressed payload as stored) to {@code ulen} bytes.
     *
     * <p>Candidate order mirrors hbkit: when {@code storedFirst} (the task disabled compression),
     * the stored bytes are tried first; otherwise LZ4, then zlib, then stored bytes whose length
     * already equals {@code ulen}. With {@code verify}, a candidate is accepted only when its MD5
     * matches {@code md5}; without verification the first decodable candidate is returned.
     *
     * @return the decoded bytes, or {@code null} when no candidate verifies (or, with
     *         verification off, no candidate could be produced at all)
     */
    static byte[] decode(byte[] raw, int ulen, byte[] md5, boolean verify, boolean storedFirst) {
        boolean tryStoredFirst = storedFirst;
        if (tryStoredFirst && raw.length == ulen && (!verify || md5Matches(raw, md5))) {
            return raw;
        }
        byte[] lz4 = tryLz4(raw, ulen);
        if (lz4 != null && (!verify || md5Matches(lz4, md5))) {
            return lz4;
        }
        byte[] zlib = tryZlib(raw, ulen);
        if (zlib != null && (!verify || md5Matches(zlib, md5))) {
            return zlib;
        }
        if (!tryStoredFirst && raw.length == ulen && (!verify || md5Matches(raw, md5))) {
            return raw;
        }
        return null;
    }

    private static byte[] tryLz4(byte[] raw, int ulen) {
        if (ulen < 0) {
            return null;
        }
        byte[] dst = new byte[ulen];
        try {
            int n = LZ4.decompress(raw, 0, raw.length, dst, 0, ulen);
            return n == ulen ? dst : null;
        } catch (RuntimeException e) {
            return null; // malformed block: LZ4Exception or friends
        }
    }

    private static byte[] tryZlib(byte[] raw, int ulen) {
        if (ulen < 0) {
            return null;
        }
        Inflater inf = new Inflater();
        try {
            inf.setInput(raw);
            byte[] dst = new byte[ulen];
            int filled = 0;
            while (filled < ulen) {
                int n = inf.inflate(dst, filled, ulen - filled);
                filled += n;
                if (inf.finished()) {
                    break;
                }
                if (n == 0) {
                    return null; // needs input that will never come, or a dictionary: truncated/corrupt
                }
            }
            return inf.finished() && filled == ulen ? dst : null;
        } catch (DataFormatException e) {
            return null;
        } finally {
            inf.end();
        }
    }

    static boolean md5Matches(byte[] data, byte[] md5) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return Arrays.equals(md.digest(data), md5);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    /** Convenience for tests and callers that want bytes rather than a stream. */
    static byte[] readAll(java.io.InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        in.transferTo(bos);
        return bos.toByteArray();
    }
}