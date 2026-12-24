package com.brandontoner.hbjava;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;

/**
 * Builds synthetic Hyper Backup archives for tests - the Java port of hbkit's {@code tests/synth.py}.
 *
 * <p>Follows the same layout as the Python fixture: version ids start at 1, bucket ids are the
 * 0-based version index, chunk keys are content-addressed across versions (a newer version's chunk
 * list points back at an older version's record, exercising the dedup chain), and every shard
 * family is a single {@code 0.idx} carrying the real 64-byte header.
 */
final class SynthArchive {

    static final int MAGIC = 0x7053A86E;
    private static final int DIR_MODE = 0040755;
    private static final int FILE_MODE = 0100644;
    private static final LZ4Compressor LZ4 = LZ4Factory.fastestInstance().fastCompressor();

    /** One backup version: share-relative path -> chunk payloads, plus optional per-file
     *  mtime_sec overrides. The default mtime is the version's timestamp, which makes every
     *  file a changed-entry candidate in every version; pin an mtime here to make a file look
     *  UNCHANGED across versions the way real archives do (stable mtime for untouched files). */
    record V(Map<String, List<byte[]>> files, long timestamp, String status, List<String> shares,
             Map<String, Long> mtimeOverrides) {

        V(Map<String, List<byte[]>> files) {
            this(files, 1700000000L + files.size(), "Complete", List.of("db_staging"), Map.of());
        }

        V(Map<String, List<byte[]>> files, List<String> shares) {
            this(files, 1700000000L + files.size(), "Complete", shares, Map.of());
        }

        V(Map<String, List<byte[]>> files, long timestamp, String status, List<String> shares) {
            this(files, timestamp, status, shares, Map.of());
        }
    }

    private SynthArchive() {
    }

    /** Build an archive with LZ4 compression (compress type 1). */
    static Path build(Path root, List<V> versions) throws IOException, SQLException {
        return build(root, versions, 1);
    }

    /** Build an archive; {@code compressType} 0 stores chunks uncompressed, 1 LZ4-compresses them. */
    static Path build(Path root, List<V> versions, int compressType) throws IOException, SQLException {
        Path hbk = root.resolve("synth.hbk");
        Path config = hbk.resolve("Config");
        Path vfDir = config.resolve("virtual_file.index");
        Path fcDir = config.resolve("file_chunk1.index");
        Path pool = hbk.resolve("Pool");
        Path ciDir = pool.resolve("chunk_index");
        Path bucketDir = pool.resolve("0").resolve("0");
        Files.createDirectories(vfDir);
        Files.createDirectories(fcDir);
        Files.createDirectories(ciDir);
        Files.createDirectories(bucketDir);

        Map<String, Long> chunkKeys = new HashMap<>(); // hex(chunk) -> chunk_index key
        ByteArrayOutputStream vf = new ByteArrayOutputStream();
        ByteArrayOutputStream fc = new ByteArrayOutputStream();
        ByteArrayOutputStream ci = new ByteArrayOutputStream();

        int vi = 0;
        for (V ver : versions) {
            int bid = vi; // one bucket per backup version, as in synth.py
            int vid = vi + 1; // version ids are 1-based, as in synth.py
            ByteArrayOutputStream bidx = new ByteArrayOutputStream();
            ByteArrayOutputStream bdat = new ByteArrayOutputStream();
            for (String share : ver.shares()) {
                buildShare(config, share, ver, vid, bid, bidx, bdat, chunkKeys, compressType, vf, fc, ci);
            }
            // bucket index file: 64-byte header, then 32-byte records
            byte[] idx = concat(hdr(2, 32, 64 + bidx.size()), bidx.toByteArray());
            Files.write(bucketDir.resolve(bid + ".index"), idx);
            Files.write(bucketDir.resolve(bid + ".bucket"), bdat.toByteArray());
            vi++;
        }

        writeFamily(vfDir, 0, 56, vf.toByteArray());
        writeFamily(fcDir, 1, 0, fc.toByteArray());
        writeFamily(ciDir, 1, 29, ci.toByteArray());

        // version_info.db: one row per version
        Path viDb = config.resolve("version_info.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + viDb.toAbsolutePath())) {
            c.createStatement().execute(
                    "CREATE TABLE version_info (id INTEGER PRIMARY KEY, timestamp INTEGER, name TEXT,"
                            + " share TEXT, status TEXT)");
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO version_info (id, timestamp, name, share, status) VALUES (?,?,?,?,?)")) {
                for (int i = 0; i < versions.size(); i++) {
                    V ver = versions.get(i);
                    ps.setInt(1, i + 1);
                    ps.setLong(2, ver.timestamp());
                    ps.setString(3, "my_ver");
                    ps.setString(4, String.join(",", ver.shares()));
                    ps.setString(5, ver.status());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }

        Files.writeString(hbk.resolve("_Syno_TaskConfig"),
                "[task_config]\nname=\"synth\"\nhost_name=\"synth-host\"\n"
                        + "data_compress_type=" + compressType + "\nenable_data_encrypt=false\n");
        return hbk;
    }

    private static void buildShare(Path config, String share, V ver, int vid, int bid,
                                   ByteArrayOutputStream bidx, ByteArrayOutputStream bdat,
                                   Map<String, Long> chunkKeys, int compressType,
                                   ByteArrayOutputStream vf, ByteArrayOutputStream fc,
                                   ByteArrayOutputStream ci) throws IOException, SQLException {
        Path shareDir = config.resolve("@Share").resolve(share);
        Files.createDirectories(shareDir);

        List<String> rels = new ArrayList<>(ver.files().keySet());
        Collections.sort(rels);
        Map<String, byte[]> dirs = new HashMap<>(); // share-relative dir path -> 20-byte node id
        List<Object[]> rows = new ArrayList<>();

        for (String rel : rels) {
            List<byte[]> chunks = ver.files().get(rel);
            long size = chunks.stream().mapToLong(c -> c.length).sum();
            List<Long> keys = new ArrayList<>();
            for (byte[] c : chunks) {
                String hex = HexFormat.of().formatHex(c);
                Long key = chunkKeys.get(hex);
                if (key == null) {
                    byte[] comp = compressType == 0 ? c : LZ4.compress(c);
                    int boff = 64 + bidx.size(); // record offset inside the index stream
                    ByteBuffer rec = ByteBuffer.allocate(28);
                    rec.putInt(comp.length).putInt(bdat.size()).putInt(c.length).put(md5(c));
                    CRC32 crc = new CRC32();
                    crc.update(rec.array(), 0, 28);
                    bidx.write(rec.array());
                    writeIntBE(bidx, (int) crc.getValue());
                    bdat.write(comp);
                    key = 64L + ci.size();
                    chunkKeys.put(hex, key);
                    ByteBuffer ciRec = ByteBuffer.allocate(29);
                    ciRec.put((byte) 0).putInt(bid).putInt(boff).put(new byte[20]);
                    ci.write(ciRec.array());
                }
                keys.add(key);
            }
            // file_chunk entry: 12-byte per-file header, then the chunk keys. The pointer
            // i64 is NOT written into the stream - it lives only in the virtual_file record
            // and points at the first key (exactly as synth.py does it).
            fc.write(new byte[12]);
            long ptr = (1L << 48) | (64L + fc.size());
            for (long k : keys) {
                writeLongBE(fc, k);
            }
            // virtual_file record: pointer i64 + 48 zero bytes
            long ovf = 64 + vf.size();
            ByteBuffer vfrec = ByteBuffer.allocate(56);
            vfrec.putLong(ptr);
            vf.write(vfrec.array());

            // tree rows: one per parent directory, then the file itself
            String[] comps = rel.split("/");
            for (int depth = 1; depth < comps.length; depth++) {
                String dpath = String.join("/", Arrays.copyOfRange(comps, 0, depth));
                byte[] did;
                boolean isNew;
                if (dirs.containsKey(dpath)) {
                    did = dirs.get(dpath);
                    isNew = false;
                } else {
                    did = sha1(share + "/" + dpath);
                    dirs.put(dpath, did);
                    isNew = true;
                }
                if (isNew) {
                    String parentPath = String.join("/", Arrays.copyOfRange(comps, 0, depth - 1));
                    byte[] parent = dirs.getOrDefault(parentPath, did); // top-level: self-parent
                    rows.add(new Object[]{did, parent, comps[depth - 1], 0L, DIR_MODE, ver.timestamp(), null});
                }
            }
            String parentPath = comps.length > 1
                    ? String.join("/", Arrays.copyOfRange(comps, 0, comps.length - 1)) : null;
            byte[] parent = parentPath == null ? null : dirs.get(parentPath);
            byte[] nid = sha1(share + "/" + rel);
            long mtime = ver.mtimeOverrides().getOrDefault(rel, ver.timestamp());
            rows.add(new Object[]{nid, parent, comps[comps.length - 1], size, FILE_MODE, mtime, ovf});
        }

        Path dbPath = shareDir.resolve(vid + ".db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
            c.createStatement().execute(
                    "CREATE TABLE version_list (name_id_v2 BLOB PRIMARY KEY, pname_id_v2 BLOB,"
                            + " off_virtual_file INTEGER, file_name TEXT, size INTEGER, mode INTEGER,"
                            + " mtime_sec INTEGER, ctime_sec INTEGER, inode INTEGER)");
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO version_list VALUES (?,?,?,?,?,?,?,?,?)")) {
                for (Object[] r : rows) {
                    ps.setBytes(1, (byte[]) r[0]);
                    if (r[1] == null) {
                        ps.setNull(2, Types.BLOB);
                    } else {
                        ps.setBytes(2, (byte[]) r[1]);
                    }
                    if (r[6] == null) {
                        ps.setNull(3, Types.INTEGER);
                    } else {
                        ps.setLong(3, (Long) r[6]);
                    }
                    ps.setString(4, (String) r[2]);
                    ps.setLong(5, (Long) r[3]);
                    ps.setLong(6, (Integer) r[4]);
                    ps.setLong(7, (Long) r[5]);
                    ps.setLong(8, (Long) r[5]);
                    ps.setLong(9, 0);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
    }

    // ------------------------------------------------------------------ byte helpers

    /** Raw LZ4 block compression, matching hbkit's {@code LZ4_compress_default} usage. */
    static byte[] lz4(byte[] data) {
        return LZ4.compress(data);
    }

    static byte[] md5(byte[] data) {
        try {
            return MessageDigest.getInstance("MD5").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] sha1(String s) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hdr(int kind, int recsize, long total) {
        ByteBuffer bb = ByteBuffer.allocate(64);
        bb.putInt(MAGIC).putInt(kind).putInt(0).putInt(0).putInt(recsize)
                .putInt((int) (total >>> 32)).putInt((int) (total & 0xFFFFFFFFL));
        return bb.array();
    }

    private static void writeFamily(Path dir, int kind, int recsize, byte[] body) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve("0.idx"), concat(hdr(kind, recsize, 64 + body.length), body));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static void writeIntBE(OutputStream out, int v) throws IOException {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeLongBE(OutputStream out, long v) throws IOException {
        for (int i = 56; i >= 0; i -= 8) {
            out.write((int) ((v >>> i) & 0xFF));
        }
    }
}