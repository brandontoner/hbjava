package com.brandontoner.hbjava;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/**
 * Resolves and reads chunk payloads: the lookup chain documented in hbkit's FORMAT.md -
 *
 * <pre>
 * virtual_file record -&gt; i64 = (file_chunk_id &lt;&lt; 48) | byte_offset
 * file_chunk&lt;id&gt;.index  -&gt; flat array of BE i64 chunk keys
 * chunk_index record    -&gt; bucket id + offset (or an indirection to another key)
 * bucket &lt;id&gt;.index     -&gt; 32-byte record: comp_len, offset, uncomp_len, md5, crc32
 * bucket &lt;id&gt;.bucket    -&gt; the compressed payload at offset
 * </pre>
 *
 * <p>Every payload is verified: CRC32 over the 28-byte index record prefix, MD5 over the decoded
 * chunk. A chunk whose decodings none of which match its recorded MD5 is an error, never a guess.
 */
final class ChunkReader implements Closeable {

    private static final int KEY_BATCH = 4096;
    private static final int MAX_OPEN_BUCKETS = 64;
    private static final int MAX_INDIRECTIONS = 16;

    private record Bucket(byte[] index, int recordSize, FileChannel data) {
    }

    private final ShardFamily virtualFile;
    private final ShardFamily chunkIndex;
    private final Map<Integer, Path> fileChunkDirs;
    private final Map<Integer, ShardFamily> fileChunks = new HashMap<>();
    private final Path pool;
    private final boolean storedFirst;
    private final CryptoProvider crypto; // nullable; Phase 2
    private final Map<Integer, Integer> bucketKeyIndex = new HashMap<>(); // encrypted archives only

    /** Upper bound on a single chunk's decompressed size when attempting CRC-field recovery.
     *  Real chunks are far smaller; this only stops a garbage {@code ulen} from driving an OOM
     *  allocation on the recovery path. CRC-valid records are never subject to it. */
    private static final int MAX_RECOVERY_DECOMPRESSED = 256 << 20; // 256 MiB

    private final AtomicLong recoveredChunks = new AtomicLong();

    private final LinkedHashMap<Integer, Bucket> buckets =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, Bucket> eldest) {
                    if (size() > MAX_OPEN_BUCKETS) {
                        try {
                            eldest.getValue().data().close();
                        } catch (IOException ignored) {
                            // best effort
                        }
                        return true;
                    }
                    return false;
                }
            };

    ChunkReader(ShardFamily virtualFile, ShardFamily chunkIndex, Map<Integer, Path> fileChunkDirs,
                Path pool, boolean storedFirst, CryptoProvider crypto) {
        this.virtualFile = virtualFile;
        this.chunkIndex = chunkIndex;
        this.fileChunkDirs = fileChunkDirs;
        this.pool = pool;
        this.storedFirst = storedFirst;
        this.crypto = crypto;
    }

    /**
     * Number of chunks whose bucket-index CRC32 failed but whose MD5-verified payload decoded
     * cleanly - i.e. corruption confined to the index record's CRC field, where the chunk bytes
     * themselves were intact and got recovered. A rising count means the archive has damaged
     * index records, but the extracted data is still correct. See {@code readChunk}.
     */
    long recoveredChunks() {
        return recoveredChunks.get();
    }

    /**
     * Extract the file described by {@code ovf} (a virtual_file record offset) and {@code size}
     * bytes into {@code out}, verifying every chunk unless {@code verify} is false.
     *
     * @throws CorruptDataException on any checksum/decompression failure or a size mismatch
     */
    void extract(long ovf, long size, boolean verify, OutputStream out) throws IOException {
        if (size == 0) {
            return; // nothing to do, even for whole-file-dedup sentinels
        }
        if (ovf < 0) {
            // Negative off_virtual_file = whole-file dedup entry stored in Pool/file_pool, which
            // hbjava cannot decode yet. RestoreDeltas guards for this before calling extract();
            // this is the backstop for other callers, and names the offending value.
            throw new HbkException("whole-file dedup entry (Pool/file_pool, off_virtual_file="
                    + ovf + ") - not supported");
        }
        byte[] ptr = virtualFile.read(ovf, 8);
        if (ptr.length < 8) {
            throw new CorruptDataException("short virtual_file record at " + ovf);
        }
        long v = ByteBuffer.wrap(ptr).getLong();
        int shard = (int) (v >> 48);
        long off = v & 0xFFFFFFFFFFFFL;
        ShardFamily fc = fileChunk(shard, ovf, v, off);

        long got = 0;
        long keys = 0;
        while (got < size) {
            byte[] blob = fc.read(off + keys * 8, KEY_BATCH * 8);
            if (blob.length == 0) {
                throw new CorruptDataException("chunk list exhausted at " + got + "/" + size
                        + " bytes (file_chunk" + shard + " @ byte_offset " + off
                        + ", virtual_file@" + ovf + ")");
            }
            for (int j = 0; j + 8 <= blob.length && got < size; j += 8) {
                long key = ByteBuffer.wrap(blob, j, 8).getLong();
                long[] ref = resolveChunk(key, 0);
                byte[] data = readChunk((int) ref[0], (int) ref[1], verify);
                got += data.length;
                out.write(data);
                keys++;
            }
        }
        if (got != size) {
            throw new CorruptDataException("size mismatch: rebuilt " + got + ", expected " + size);
        }
    }

    /** Follow chunk_index indirections and return {@code {bucketId, bucketIndexOffset}}. */
    private long[] resolveChunk(long key, int depth) throws IOException {
        if (depth > MAX_INDIRECTIONS) {
            throw new CorruptDataException("chunk_index cite loop");
        }
        int n = chunkIndex.recordSize;
        byte[] r = chunkIndex.read(key, n);
        if (r.length < Math.min(n, 9)) {
            throw new CorruptDataException("short chunk_index record at " + key
                    + " (shard " + (key / Fs.SHARD_SIZE) + " of " + chunkIndex.total()
                    + " bytes" + (depth > 0 ? ", via " + depth + " indirect link(s)" : "")
                    + "; that shard is missing from the archive or the key is damaged)");
        }
        if (n == 16) {
            // older archives: {i32 bucket_id, i32 offset} directly
            return new long[]{ByteBuffer.wrap(r, 0, 4).getInt(), ByteBuffer.wrap(r, 4, 4).getInt()};
        }
        if ((r[0] & 1) != 0) {
            long cite = ByteBuffer.wrap(r, 1, 8).getLong();
            return resolveChunk(cite, depth + 1);
        }
        return new long[]{ByteBuffer.wrap(r, 1, 4).getInt(), ByteBuffer.wrap(r, 5, 4).getInt()};
    }

    /** Read, verify and (for encrypted archives) decrypt one chunk payload. */
    private byte[] readChunk(int bucketId, int bucketIndexOffset, boolean verify) throws IOException {
        Bucket b = bucket(bucketId);
        int n = b.recordSize();
        int boff = bucketIndexOffset;
        if (boff < 0 || boff + n > b.index().length) {
            throw new CorruptDataException("bucket " + bucketId + " index truncated at " + boff);
        }
        int clen = ByteBuffer.wrap(b.index(), boff, 4).getInt();
        int off = ByteBuffer.wrap(b.index(), boff + 4, 4).getInt();
        int ulen = ByteBuffer.wrap(b.index(), boff + 8, 4).getInt();
        byte[] md5 = Arrays.copyOfRange(b.index(), boff + 12, boff + 28);
        if (clen < 0 || ulen < 0) {
            throw new CorruptDataException("bucket " + bucketId + " record claims negative lengths");
        }
        // The index-record CRC32 (bytes 28..31) covers only the 28 metadata bytes, NOT the payload;
        // the MD5 below is the authoritative check on the chunk bytes. A CRC failure with an intact
        // prefix can still point at a chunk that is itself intact - e.g. a torn write that zeroed
        // only the CRC field (seen in the field: bucket 210517 record 6245, where the stored CRC's
        // top three bytes matched and just the last was zeroed). So a CRC mismatch no longer aborts
        // immediately: we verify the MD5 and recover when it matches, failing only when the payload
        // itself does not verify. This keeps "never silently wrong bytes" intact - recovery only
        // ever returns MD5-verified data.
        boolean crcBad = false;
        if (verify && n == 32) {
            int storedCrc = ByteBuffer.wrap(b.index(), boff + 28, 4).getInt();
            CRC32 crc = new CRC32();
            crc.update(b.index(), boff, 28);
            crcBad = ((int) crc.getValue()) != storedCrc;
        }
        if (crcBad) {
            // Guard the recovery path against a garbage prefix: the payload must fit inside the
            // bucket file and the decompressed size must stay allocatable, otherwise refuse to
            // chase a corrupt record (and risk an OOM on a bogus length) instead of trying to read.
            long bucketLen = b.data().size();
            if (off < 0 || off + clen > bucketLen || ulen > MAX_RECOVERY_DECOMPRESSED) {
                throw new CorruptDataException("bucket index CRC32 mismatch b" + bucketId + "@" + boff
                        + " with implausible fields (off=" + off + " clen=" + clen + " ulen=" + ulen
                        + " bucketLen=" + bucketLen + ") - not recoverable");
            }
        }
        byte[] raw = new byte[clen];
        int got = ShardFamily.readFully(b.data(), raw, clen, off);
        if (got < clen) {
            throw new CorruptDataException("bucket " + bucketId + " payload truncated at " + off);
        }
        if (crypto != null) {
            return decryptChunk(bucketId, boff, raw, ulen, md5);
        }
        byte[] data = Codecs.decode(raw, ulen, md5, verify, storedFirst);
        if (data == null) {
            if (crcBad) {
                throw new CorruptDataException("bucket index CRC32 and payload MD5 both mismatch"
                        + " b" + bucketId + "@" + boff + " (want=" + ulen + ")");
            }
            throw new CorruptDataException("MD5 mismatch b" + bucketId + "@" + boff
                    + ": no decoding matches (want=" + ulen + ")");
        }
        if (crcBad) {
            // CRC was bad but the MD5-verified payload decoded cleanly: the corruption was confined
            // to the index record's CRC field and the chunk bytes are correct. Count it so callers
            // can see the archive has damaged index records even though extraction succeeded.
            recoveredChunks.incrementAndGet();
        }
        return data;
    }

    /**
     * Encrypted path (Phase 2): no record says which version's key wrote a chunk, so try the key
     * that last worked for this bucket first, then the rest; accept only an MD5 match.
     */
    private byte[] decryptChunk(int bucketId, int boff, byte[] raw, int ulen, byte[] md5)
            throws IOException {
        int n = crypto.keyCount();
        int first = bucketKeyIndex.getOrDefault(bucketId, 0);
        for (int k = 0; k < n; k++) {
            int ki = (first + k) % n; // the key that last worked for this bucket goes first
            byte[] plain = crypto.decryptChunk(raw, ki);
            byte[] data = Codecs.decode(plain, ulen, md5, true, storedFirst);
            if (data != null) {
                bucketKeyIndex.put(bucketId, ki);
                return data;
            }
        }
        throw new CorruptDataException("no data key decodes b" + bucketId + "@" + boff
                + " (" + n + " tried, want=" + ulen + ")");
    }

    /**
     * The file_chunk shard family for {@code shard}, opened on first use. A pointer whose shard
     * id has no directory in the archive means the virtual_file record is damaged (or written by
     * something hbjava misreads) - never silently read "something else". The error names the
     * record, the raw pointer it held and the shard ids the archive does have, so the failure can
     * be diagnosed from the log alone, without re-probing the archive.
     */
    private ShardFamily fileChunk(int shard, long ovf, long v, long off) throws IOException {
        ShardFamily fc = fileChunks.get(shard);
        if (fc != null) {
            return fc;
        }
        Path dir = fileChunkDirs.get(shard);
        if (dir == null) {
            throw new CorruptDataException("no file_chunk" + shard + ".index in archive"
                    + " (virtual_file record at ovf=" + ovf + " holds pointer 0x"
                    + Long.toHexString(v) + " -> shard " + shard + " @ byte_offset " + off
                    + "; this archive has file_chunk ids " + new TreeSet<>(fileChunkDirs.keySet())
                    + ")");
        }
        fc = new ShardFamily(dir);
        fileChunks.put(shard, fc);
        return fc;
    }

    private Bucket bucket(int bucketId) throws IOException {
        Bucket b = buckets.get(bucketId);
        if (b != null) {
            return b;
        }
        b = openBucket(bucketId);
        buckets.put(bucketId, b);
        return b;
    }

    private Bucket openBucket(int bucketId) throws IOException {
        Path sub = pool.resolve(String.valueOf(bucketId >> 11));
        String name = String.valueOf(bucketId & 0x7FF);
        // A chunk_index record that decodes to a bucket the archive does not have is damaged
        // metadata (a torn/zeroed record, or a corrupt chunk-key list pointing at a garbage
        // bid), not an environmental I/O error. Raise it as CorruptDataException so
        // RestoreDeltas can skip past it under --on-corrupt skip; a bare NoSuchFileException
        // from Files.list would otherwise be wrapped and kept fatal. (Real case: a zeroed tail
        // of a file_chunk key list decoded to bid 32543220 -> bucket dir Pool/0/15890, which
        // the archive never had.)
        if (!Files.isDirectory(sub)) {
            throw new CorruptDataException("chunk_index record points to bucket " + bucketId
                    + " (dir " + (bucketId >> 11) + ", file " + (bucketId & 0x7FF)
                    + "), but bucket directory " + sub + " does not exist - the chunk_index record"
                    + " or the file's chunk-key list is damaged, or the archive is missing this"
                    + " bucket");
        }
        Path indexPath;
        try {
            indexPath = Fs.resolveGeneration(sub, name + ".index");
        } catch (HbkException e) {
            throw new CorruptDataException("bucket directory " + sub + " exists but has no " + name
                    + ".index - the bucket index is missing (archive truncated or damaged)", e);
        }
        byte[] idx = Files.readAllBytes(indexPath);
        if (idx.length < ShardFamily.HEADER_SIZE) {
            throw new UnsupportedArchiveException("bucket " + bucketId + ": index shorter than header");
        }
        ByteBuffer bb = ByteBuffer.wrap(idx);
        int magic = bb.getInt(0);
        if (magic != ShardFamily.MAGIC) {
            throw new UnsupportedArchiveException(String.format(
                    "bucket %d: bad index magic 0x%08X", bucketId, magic));
        }
        int recordSize = bb.getInt(16); // header word w4: magic, kind, variant, -, recsize
        if (recordSize != 28 && recordSize != 32) {
            throw new UnsupportedArchiveException("bucket " + bucketId + ": index record size "
                    + recordSize + ", only 28 and 32 are implemented");
        }
        Path dataPath;
        try {
            dataPath = Fs.resolveGeneration(sub, name + ".bucket");
        } catch (HbkException e) {
            throw new CorruptDataException("bucket " + bucketId + " has " + name
                    + ".index but no " + name + ".bucket - the bucket payload is missing"
                    + " (archive truncated or damaged)", e);
        }
        FileChannel data = FileChannel.open(dataPath, StandardOpenOption.READ);
        return new Bucket(idx, recordSize, data);
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        for (ShardFamily fc : fileChunks.values()) {
            try {
                fc.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        fileChunks.clear();
        for (Bucket b : buckets.values()) {
            try {
                b.data().close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        buckets.clear();
        if (first != null) {
            throw first;
        }
    }
}