package com.brandontoner.hbjava;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * One index family: a directory of {@code <N>.idx[.<generation>]} shard files that concatenate
 * into a single logical byte stream.
 *
 * <p>Each shard holds up to {@value #SHARD_SIZE} bytes of the stream; a record may straddle a
 * shard boundary. Only shard 0 carries the 64-byte header (magic {@value #MAGIC}, record size,
 * total length); records begin at stream offset 64. Shard ids are the numbers in the filenames and
 * need not be contiguous: a missing shard leaves a gap, and reads that fall in a gap return short
 * rather than silently reading the neighbouring shard's bytes.
 *
 * <p>Shards may also live in <em>subdirectories</em> of the family directory: once a family passes
 * 4095 shards, Synology fans the overflow into subdirectories (a real archive's
 * {@code Pool/chunk_index/1/} holds shards 4096..5445 while 0..4095 stay flat). The shard scan
 * therefore walks the whole tree and matches {@code <N>.idx[.<gen>]} at any depth; a shard's
 * logical offset is always {@code id * SHARD_SIZE} no matter where its file lives.
 *
 * <p>Not thread-safe; one instance is used by one {@link HyperBackup} on one thread.
 */
final class ShardFamily implements Closeable {

    static final int MAGIC = 0x7053A86E;
    static final int HEADER_SIZE = 64;
    static final int SHARD_SIZE = Fs.SHARD_SIZE;
    private static final Pattern SHARD_NAME = Pattern.compile("^(\\d+)\\.idx(?:\\.(\\d+))?$");
    private static final int MAX_OPEN = 64;

    final Path dir;
    final int kind;
    final int variant;
    final int recordSize;
    final long declaredTotal;

    private final List<Path> files;          // in ascending shard-id order
    private final Map<Integer, Integer> positionOfShard = new HashMap<>(); // shard id -> index in files
    private final long[] starts;             // starts[i] = shardId * SHARD_SIZE (gaps preserved)
    private final long[] sizes;              // SHARD_SIZE except the last shard, which is its real size
    private final long total;

    private final LinkedHashMap<Integer, FileChannel> open =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, FileChannel> eldest) {
                    if (size() > MAX_OPEN) {
                        try {
                            eldest.getValue().close();
                        } catch (IOException ignored) {
                            // best effort; the handle will be reclaimed by the OS
                        }
                        return true;
                    }
                    return false;
                }
            };

    ShardFamily(Path dir) throws IOException {
        this.dir = dir;

        // Resolve the highest generation per shard id, skipping AppleDouble junk. Walk the whole
        // tree: families past 4095 shards fan their overflow into subdirectories (see class doc).
        Map<Integer, Path> byId = new HashMap<>();
        Map<Integer, Integer> genOf = new HashMap<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isDirectory(p)) {
                    continue;
                }
                String name = p.getFileName().toString();
                if (Fs.isAppleDouble(name)) {
                    continue;
                }
                Matcher m = SHARD_NAME.matcher(name);
                if (!m.matches()) {
                    continue;
                }
                int id = Integer.parseInt(m.group(1));
                int gen = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
                Integer have = genOf.get(id);
                if (have == null || gen > have) {
                    genOf.put(id, gen);
                    byId.put(id, p);
                } else if (have == gen && !byId.get(id).equals(p)) {
                    throw new HbkException("shard " + id + " appears at generation " + gen
                            + " in two places under " + dir + ": " + byId.get(id) + " and " + p);
                }
            }
        }
        if (byId.isEmpty()) {
            throw new HbkException("no .idx shards in " + dir);
        }
        List<Integer> ids = new ArrayList<>(byId.keySet());
        ids.sort(Integer::compare);
        this.files = new ArrayList<>(ids.size());
        this.starts = new long[ids.size()];
        this.sizes = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            int id = ids.get(i);
            positionOfShard.put(id, i);
            files.add(byId.get(id));
            starts[i] = (long) id * SHARD_SIZE;
            sizes[i] = SHARD_SIZE;
        }
        long lastSize = Files.size(files.get(files.size() - 1));
        sizes[sizes.length - 1] = lastSize;
        this.total = starts[starts.length - 1] + lastSize;

        // Header lives at stream offset 0, i.e. the start of the lowest-numbered shard.
        byte[] header = new byte[HEADER_SIZE];
        try (FileChannel fh = FileChannel.open(files.get(0), StandardOpenOption.READ)) {
            int got = readFully(fh, header, HEADER_SIZE, 0);
            if (got < HEADER_SIZE) {
                throw new UnsupportedArchiveException(dir + ": shard 0 is shorter than its header");
            }
        }
        ByteBuffer bb = ByteBuffer.wrap(header);
        int[] w = new int[16];
        for (int i = 0; i < 16; i++) {
            w[i] = bb.getInt();
        }
        if (w[0] != MAGIC) {
            throw new UnsupportedArchiveException(String.format(
                    "%s: bad magic 0x%08X, expected 0x%08X", dir, w[0], MAGIC));
        }
        this.kind = w[1];
        this.variant = w[2];
        this.recordSize = w[4];
        this.declaredTotal = ((long) w[5] << 32) | (w[6] & 0xFFFFFFFFL);
    }

    /** Total logical stream length (highest shard id + its size). */
    long total() {
        return total;
    }

    /**
     * Read up to {@code n} bytes at logical offset {@code off}. Returns fewer bytes only when the
     * read runs past the end of the stream or into a gap between shards - callers must check the
     * length, because a short read here means "do not trust this data", never "pad it".
     */
    byte[] read(long off, int n) throws IOException {
        if (off < 0 || n <= 0 || off >= total) {
            return new byte[0];
        }
        byte[] out = new byte[0];
        long remaining = n;
        long cur = off;
        int i = (int) (off / SHARD_SIZE);
        while (remaining > 0) {
            Integer pos = positionOfShard.get(i);
            if (pos == null) {
                break; // gap in the shard sequence: stop rather than read the neighbour's bytes
            }
            long st = starts[pos];
            int take = (int) Math.min(remaining, st + sizes[pos] - cur);
            if (take <= 0) {
                break;
            }
            FileChannel fh = openShard(pos);
            byte[] buf = new byte[take];
            int got = readFully(fh, buf, take, cur - st);
            if (got < take) {
                break; // short shard (truncated copy?): stop rather than misalign
            }
            byte[] grown = new byte[out.length + got];
            System.arraycopy(out, 0, grown, 0, out.length);
            System.arraycopy(buf, 0, grown, out.length, got);
            out = grown;
            cur += got;
            remaining -= got;
            i++;
        }
        return out;
    }

    /** Read one big-endian i64 at {@code off}; throws if the record is short. */
    long readLong(long off) throws IOException {
        byte[] r = read(off, 8);
        if (r.length < 8) {
            throw new CorruptDataException("short i64 read at " + off + " in " + dir);
        }
        return ByteBuffer.wrap(r).getLong();
    }

    private FileChannel openShard(int pos) throws IOException {
        FileChannel fh = open.get(pos);
        if (fh == null) {
            fh = FileChannel.open(files.get(pos), StandardOpenOption.READ);
            open.put(pos, fh);
        }
        return fh;
    }

    static int readFully(FileChannel ch, byte[] buf, int len, long pos) throws IOException {
        int got = 0;
        while (got < len) {
            int n = ch.read(ByteBuffer.wrap(buf, got, len - got), pos + got);
            if (n < 0) {
                break;
            }
            got += n;
        }
        return got;
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        for (FileChannel fh : open.values()) {
            try {
                fh.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        open.clear();
        if (first != null) {
            throw first;
        }
    }
}