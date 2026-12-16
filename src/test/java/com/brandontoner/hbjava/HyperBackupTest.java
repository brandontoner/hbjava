package com.brandontoner.hbjava;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Behavioural port of hbkit's archive tests (see hbkit/tests/test_hbkit.py): byte-exact
 * extraction, version selection, generation resolution, shard gaps, corruption detection,
 * sidecar pruning and encryption rejection.
 */
class HyperBackupTest {

    @TempDir
    Path tmp;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static long localEpoch(int year, int month, int day, int hour) {
        return LocalDateTime.of(year, month, day, hour, 0)
                .atZone(ZoneId.systemDefault()).toEpochSecond();
    }

    // ------------------------------------------------------------------ happy path

    @Test
    void walksAndExtractsByteExact() throws Exception {
        byte[] hello = bytes("Hello, Hyper Backup!\n".repeat(100));
        byte[] world = bytes("Second file contents ".repeat(50));
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(Map.of(
                "docs/readme.txt", List.of(hello),
                "docs/nested/notes.txt", List.of(world),
                "top.txt", List.of(hello))))); // same content as docs/readme.txt: dedup

        try (HyperBackup hb = HyperBackup.open(hbk)) {
            assertFalse(hb.isEncrypted());
            assertEquals(List.of("db_staging"), hb.shares());

            Map<String, byte[]> files = new LinkedHashMap<>();
            List<String> order = new ArrayList<>();
            hb.walk(new ArchiveVisitor() {
                @Override
                public void visitShare(String share) {
                    order.add("share:" + share);
                }

                @Override
                public void visitDirectory(ArchiveEntry dir) {
                    order.add("dir:" + dir.path());
                }

                @Override
                public void visitFile(ArchiveEntry file) throws IOException {
                    order.add("file:" + file.path());
                    files.put(file.path(), hb.readBytes(file));
                }
            });

            // pre-order: directories before their contents; dirs first within a directory
            assertEquals(List.of(
                    "share:db_staging",
                    "dir:docs",
                    "dir:docs/nested",
                    "file:docs/nested/notes.txt",
                    "file:docs/readme.txt",
                    "file:top.txt"), order);

            assertArrayEquals(hello, files.get("docs/readme.txt"));
            assertArrayEquals(world, files.get("docs/nested/notes.txt"));
            assertArrayEquals(hello, files.get("top.txt"));

            // entries carry metadata too
            List<ArchiveEntry> entries = hb.entries("db_staging");
            ArchiveEntry readme = entries.stream()
                    .filter(e -> e.path().equals("docs/readme.txt")).findFirst().orElseThrow();
            assertEquals(hello.length, readme.size());
            assertFalse(ArchiveEntry.isDirMode(readme.mode()));
            assertFalse(readme.directory());
        }
    }

    @Test
    void zeroByteFileAndRootLevelFile() throws Exception {
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(Map.of(
                "empty.txt", List.of(),
                "root.txt", List.of(bytes("at the root\n"))))));
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            Map<String, byte[]> files = new LinkedHashMap<>();
            hb.walk(new ArchiveVisitor() {
                @Override
                public void visitFile(ArchiveEntry file) throws IOException {
                    files.put(file.path(), hb.readBytes(file));
                }
            });
            assertEquals(0, files.get("empty.txt").length);
            assertArrayEquals(bytes("at the root\n"), files.get("root.txt"));
        }
    }

    @Test
    void uncompressedArchivesRestore() throws Exception {
        byte[] data = bytes("stored, not compressed ".repeat(30));
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(
                Map.of("f.txt", List.of(data)))), 0);
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            assertEquals("0", hb.taskConfig().get("data_compress_type"));
            assertArrayEquals(data, hb.readBytes(singleFile(hb, "f.txt")));
        }
    }

    @Test
    void sidecarsArePruned() throws Exception {
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(Map.of(
                "real.txt", List.of(bytes("keep\n")),
                "@eaDir/real.txt@SynoEAStream", List.of(bytes("prune\n")),
                "@eaDir/thumb.png", List.of(bytes("prune\n"))))));
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            List<String> paths = hb.entries("db_staging").stream().map(ArchiveEntry::path).toList();
            assertEquals(List.of("real.txt"), paths);
        }
    }

    @Test
    void multiShareWalkIsSortedAndComplete() throws Exception {
        byte[] x = bytes("shared content\n");
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(
                Map.of("f.txt", List.of(x)), List.of("b_share", "a_share"))));
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            assertEquals(List.of("a_share", "b_share"), hb.shares());
            Map<String, byte[]> files = new LinkedHashMap<>();
            hb.walk(new ArchiveVisitor() {
                @Override
                public void visitFile(ArchiveEntry file) throws IOException {
                    files.put(file.share() + ":" + file.path(), hb.readBytes(file));
                }
            });
            assertArrayEquals(x, files.get("a_share:f.txt"));
            assertArrayEquals(x, files.get("b_share:f.txt"));
        }
    }

    // ------------------------------------------------------------------ versions

    @Test
    void versionSelection() throws Exception {
        byte[] a = bytes("v1 content\n");
        byte[] b = bytes("v2 content\n");
        byte[] c = bytes("v3 content\n");
        long t1 = localEpoch(2023, 11, 15, 12);
        long t2 = localEpoch(2023, 11, 16, 12);
        long t3 = localEpoch(2023, 11, 17, 12);
        Path hbk = SynthArchive.build(tmp, List.of(
                new SynthArchive.V(Map.of("f.txt", List.of(a)), t1, "Complete", List.of("db_staging")),
                new SynthArchive.V(Map.of("f.txt", List.of(a, b)), t2, "Incomplete", List.of("db_staging")),
                new SynthArchive.V(Map.of("f.txt", List.of(a, b, c)), t3, "Complete", List.of("db_staging"))));

        try (HyperBackup hb = HyperBackup.open(hbk)) {
            List<BackupVersion> vs = hb.versions();
            assertEquals(3, vs.size());
            assertEquals(1, vs.get(0).id());
            assertEquals(Boolean.TRUE, vs.get(0).complete());
            assertEquals(Boolean.FALSE, vs.get(1).complete());
            assertEquals(Boolean.TRUE, vs.get(2).complete());

            // default: newest complete version (3)
            byte[] all = concat(a, b, c);
            assertArrayEquals(all, hb.readBytes(singleFile(hb, "f.txt")));

            // unfinished versions are refused unless allowed
            assertThrows(VersionNotFoundException.class, () -> hb.selectVersion(2));
            hb.selectVersion(2, true);
            assertArrayEquals(concat(a, b), hb.readBytes(singleFile(hb, "f.txt")));

            // explicit ids
            hb.selectVersion(1);
            assertArrayEquals(a, hb.readBytes(singleFile(hb, "f.txt")));

            // @date: newest complete not later than the moment
            hb.selectVersion("@2023-11-15");
            assertArrayEquals(a, hb.readBytes(singleFile(hb, "f.txt")));
            hb.selectVersion("@2023-11-16"); // v2 exists but is incomplete
            assertArrayEquals(a, hb.readBytes(singleFile(hb, "f.txt")));
            hb.selectVersion("@2023-11-17");
            assertArrayEquals(all, hb.readBytes(singleFile(hb, "f.txt")));

            // errors
            assertThrows(VersionNotFoundException.class, () -> hb.selectVersion(99));
            assertThrows(InvalidVersionSpecException.class, () -> hb.selectVersion("abc"));
            assertThrows(InvalidVersionSpecException.class, () -> hb.selectVersion("@nonsense"));
            assertThrows(VersionNotFoundException.class, () -> hb.selectVersion("@2020-01-01"));
        }
    }

    @Test
    void fallsBackToShareVersionListsWithoutVersionInfo() throws Exception {
        byte[] data = bytes("fallback\n");
        Path hbk = SynthArchive.build(tmp, List.of(
                new SynthArchive.V(Map.of("f.txt", List.of(data))),
                new SynthArchive.V(Map.of("f.txt", List.of(data, bytes("more\n"))))));
        Files.delete(hbk.resolve("Config").resolve("version_info.db"));
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            List<BackupVersion> vs = hb.versions();
            assertEquals(List.of(1, 2), vs.stream().map(BackupVersion::id).toList());
            assertEquals(null, vs.get(0).timestamp());
            assertEquals(null, vs.get(0).status());
            // default: newest version list of the share
            assertArrayEquals(concat(data, bytes("more\n")), hb.readBytes(singleFile(hb, "f.txt")));
        }
    }

    // ------------------------------------------------------------------ format details

    @Test
    void generationSuffixesAreResolvedToTheHighest() throws Exception {
        byte[] data = bytes("generation test\n");
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(
                Map.of("f.txt", List.of(data)))));
        Path config = hbk.resolve("Config");
        // rename everything to a higher generation, interleaving junk that must be ignored
        rename(config.resolve("virtual_file.index").resolve("0.idx"), "0.idx.3");
        rename(config.resolve("file_chunk1.index").resolve("0.idx"), "0.idx.5");
        rename(hbk.resolve("Pool").resolve("chunk_index").resolve("0.idx"), "0.idx.2");
        Path bucketDir = hbk.resolve("Pool").resolve("0").resolve("0");
        rename(bucketDir.resolve("0.index"), "0.index.2");
        rename(bucketDir.resolve("0.bucket"), "0.bucket.7");
        rename(config.resolve("version_info.db"), "version_info.db.4");
        rename(config.resolve("@Share").resolve("db_staging").resolve("1.db"), "1.db.6");
        rename(hbk.resolve("_Syno_TaskConfig"), "_Syno_TaskConfig.1");
        Files.writeString(config.resolve("virtual_file.index").resolve("._0.idx"), "junk");

        try (HyperBackup hb = HyperBackup.open(hbk)) {
            assertArrayEquals(data, hb.readBytes(singleFile(hb, "f.txt")));
        }
    }

    @Test
    void shardGapsReturnShortReadsInsteadOfNeighbourBytes() throws Exception {
        Path fam = tmp.resolve("gap.index");
        Files.createDirectories(fam);
        byte[] body0 = new byte[Fs.SHARD_SIZE - 64];
        Arrays.fill(body0, (byte) 0xAA);
        byte[] hdr = ByteBufferHelper.hdr(0, 56, Fs.SHARD_SIZE);
        Files.write(fam.resolve("0.idx"), ByteBufferHelper.concat(hdr, body0));
        byte[] body2 = bytes("shard two data");
        Files.write(fam.resolve("2.idx"), body2); // no header: only shard 0 carries one

        try (ShardFamily sf = new ShardFamily(fam)) {
            assertEquals(56, sf.recordSize);
            // inside shard 0: real data
            assertArrayEquals(body0, sf.read(64, body0.length));
            // inside the gap (shard 1 is missing): nothing, never shard 2's bytes
            assertEquals(0, sf.read(Fs.SHARD_SIZE, 64).length);
            // shard 2 is addressable at 2 * SHARD_SIZE
            assertArrayEquals(body2, sf.read(2L * Fs.SHARD_SIZE, body2.length));
        }
    }

    @Test
    void shardsInSubdirectoriesArePartOfTheFamily() throws Exception {
        Path fam = tmp.resolve("fanout.index");
        Files.createDirectories(fam);
        byte[] body0 = new byte[Fs.SHARD_SIZE - 64];
        Arrays.fill(body0, (byte) 0xAA);
        Files.write(fam.resolve("0.idx"),
                ByteBufferHelper.concat(ByteBufferHelper.hdr(0, 56, Fs.SHARD_SIZE), body0));
        // Overflow fan-out: once a family passes 4095 shards, Synology moves the rest into
        // subdirectories (a real archive's chunk_index/1/ holds shards 4096+). Also exercise
        // generation resolution ACROSS levels: stale top-level copy is gen 9, subdir copy gen 731.
        Files.write(fam.resolve("4096.idx.9"), bytes("stale top-level copy"));
        Files.createDirectories(fam.resolve("1"));
        byte[] bodyHigh = bytes("high-shard data in subdirectory");
        Files.write(fam.resolve("1").resolve("4096.idx.731"), bodyHigh);
        // Sidecar junk in a subdirectory must be ignored like anywhere else.
        Files.createDirectories(fam.resolve("@eaDir"));
        Files.writeString(fam.resolve("@eaDir").resolve("._4096.idx.731"), "junk");

        try (ShardFamily sf = new ShardFamily(fam)) {
            assertEquals(56, sf.recordSize);
            assertArrayEquals(body0, sf.read(64, body0.length));
            // Shard 4096 is addressable at 4096 * SHARD_SIZE despite living in a subdirectory,
            // and the higher generation wins over the shallower stale copy.
            assertArrayEquals(bodyHigh, sf.read(4096L * Fs.SHARD_SIZE, bodyHigh.length));
            // The gap between shard 0 and shard 4096 still reads short, never neighbour bytes.
            assertEquals(0, sf.read(Fs.SHARD_SIZE, 64).length);
            assertEquals(4096L * Fs.SHARD_SIZE + bodyHigh.length, sf.total());
        }
    }

    @Test
    void sameShardAtSameGenerationInTwoPlacesFails() throws Exception {
        Path fam = tmp.resolve("dup.index");
        Files.createDirectories(fam);
        Files.createDirectories(fam.resolve("1"));
        Files.write(fam.resolve("0.idx"),
                ByteBufferHelper.concat(ByteBufferHelper.hdr(0, 56, Fs.SHARD_SIZE), new byte[64]));
        Files.write(fam.resolve("1").resolve("0.idx"), new byte[64]);
        assertThrows(HbkException.class, () -> new ShardFamily(fam));
    }

    // ------------------------------------------------------------------ failures

    @Test
    void corruptChunkFailsLoudly() throws Exception {
        byte[] data = bytes("corrupt me ".repeat(40));
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(
                Map.of("f.txt", List.of(data)))));
        Path bucket = hbk.resolve("Pool").resolve("0").resolve("0").resolve("0.bucket");
        byte[] raw = Files.readAllBytes(bucket);
        raw[raw.length / 2] ^= (byte) 0xFF;
        Files.write(bucket, raw);
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            assertThrows(CorruptDataException.class, () -> hb.readBytes(singleFile(hb, "f.txt")));
        }
    }

    @Test
    void recoversChunkWithCorruptIndexCrcButIntactPayload() throws Exception {
        byte[] data = bytes("recoverable chunk contents\n");
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(
                Map.of("f.txt", List.of(data)))));
        // Corrupt ONLY the bucket-index CRC field of record 0 (file offset 64 + 28), leaving the
        // 28-byte prefix (clen/off/ulen/md5) and the payload intact - the CRC-field-only damage
        // pattern confirmed in the field (a torn write that zeroed the CRC byte; the stored CRC's
        // other bytes still matched). Extraction must recover the chunk via its MD5, not fail.
        Path idx = hbk.resolve("Pool").resolve("0").resolve("0").resolve("0.index");
        byte[] raw = Files.readAllBytes(idx);
        raw[64 + 28] ^= (byte) 0xFF;
        Files.write(idx, raw);
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            assertArrayEquals(data, hb.readBytes(singleFile(hb, "f.txt")));
            assertEquals(1L, hb.recoveredChunks(), "CRC-bad but MD5-valid chunk should be recovered");
        }
    }

    @Test
    void encryptedArchivesAreRejectedWithoutACryptoProvider() throws Exception {
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(
                Map.of("f.txt", List.of(bytes("secret\n"))))));
        Files.writeString(hbk.resolve("_Syno_TaskConfig"),
                "[task_config]\nname=\"synth\"\ndata_compress_type=1\nenable_data_encrypt=true\n");
        assertTrue(HyperBackup.isEncrypted(hbk));
        assertThrows(NeedPasswordException.class, () -> HyperBackup.open(hbk));
    }

    @Test
    void missingArchiveIsACleanError() {
        assertThrows(HbkException.class, () -> HyperBackup.open(tmp.resolve("nope.hbk")));
    }

    @Test
    void extractingADirectoryIsAnError() throws Exception {
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(
                Map.of("sub/f.txt", List.of(bytes("x\n"))))));
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            ArchiveEntry dir = hb.entries("db_staging").stream()
                    .filter(ArchiveEntry::directory).findFirst().orElseThrow();
            assertThrows(HbkException.class, () -> hb.extract(dir, new ByteArrayOutputStream()));
        }
    }

    // ------------------------------------------------------------------ parseMoment

    @Test
    void parseMomentCoversTheRequestedInterval() throws Exception {
        ZoneId zone = ZoneId.systemDefault();
        long dayEnd = LocalDateTime.of(2023, 11, 16, 0, 0).atZone(zone).toEpochSecond() - 1;
        assertEquals(dayEnd, HyperBackup.parseMoment("2023-11-15"));
        long minuteEnd = LocalDateTime.of(2023, 11, 15, 12, 30).atZone(zone).toEpochSecond() + 59;
        assertEquals(minuteEnd, HyperBackup.parseMoment("2023-11-15 12:30"));
        long secondEnd = LocalDateTime.of(2023, 11, 15, 12, 30, 45).atZone(zone).toEpochSecond();
        assertEquals(secondEnd, HyperBackup.parseMoment("2023-11-15 12:30:45"));
        assertEquals(secondEnd, HyperBackup.parseMoment("2023-11-15T12:30:45"));
        assertThrows(InvalidVersionSpecException.class, () -> HyperBackup.parseMoment("not a date"));
        assertThrows(InvalidVersionSpecException.class, () -> HyperBackup.parseMoment("2023-02-30"));
    }

    // ------------------------------------------------------------------ helpers

    private static ArchiveEntry singleFile(HyperBackup hb, String path) throws IOException {
        return hb.entries("db_staging").stream()
                .filter(e -> e.path().equals(path) && e.isFile()).findFirst().orElseThrow();
    }

    @Test
    void danglingFileChunkShardErrorNamesPointerAndAvailableIds() throws Exception {
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(Map.of(
                "docs/readme.txt", List.of(bytes("content\n".repeat(100)))))));
        Path config = hbk.resolve("Config");
        // Keep the shard scan satisfied with an empty second shard dir, then hide the real one:
        // every pointer in the archive now dangles at shard 1, which the archive no longer has.
        Files.createDirectory(config.resolve("file_chunk2.index"));
        Files.move(config.resolve("file_chunk1.index"), config.resolve("file_chunk1.index.off"));
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            ArchiveEntry readme = hb.entries("db_staging").stream()
                    .filter(e -> e.path().equals("docs/readme.txt"))
                    .findFirst().orElseThrow();
            CorruptDataException cd = assertThrows(CorruptDataException.class,
                    () -> hb.readBytes(readme));
            String m = cd.getMessage();
            assertTrue(m.contains("no file_chunk1.index in archive"), m);
            assertTrue(m.contains("virtual_file record at ovf="), m);
            assertTrue(m.contains("pointer 0x"), m);
            assertTrue(m.contains("shard 1"), m);
            assertTrue(m.contains("byte_offset"), m);
            assertTrue(m.contains("[2]"), m); // the only shard the archive now has
        }
    }

    @Test
    void chunkPointingAtMissingBucketDirIsCorruptDataNotFatalIo() throws Exception {
        Path hbk = SynthArchive.build(tmp, List.of(new SynthArchive.V(Map.of(
                "f.txt", List.of(bytes("payload\n".repeat(10)))))));
        // Corrupt the single chunk_index record's bid so it decodes to bucket 2048, whose bucket
        // directory (Pool/0/1) the archive does not have - the damaged-metadata case that used to
        // surface as a bare NoSuchFileException (fatal even under --on-corrupt skip). Record 0
        // lives at file offset 64; the bid is the big-endian i32 at record offset 1.
        Path ci = hbk.resolve("Pool").resolve("chunk_index").resolve("0.idx");
        byte[] raw = Files.readAllBytes(ci);
        int bidOff = 64 + 1;
        raw[bidOff] = 0;
        raw[bidOff + 1] = 0;
        raw[bidOff + 2] = 8; // 2048 big-endian -> dir 2048 >> 11 = 1, which the archive lacks
        raw[bidOff + 3] = 0;
        Files.write(ci, raw);
        try (HyperBackup hb = HyperBackup.open(hbk)) {
            ArchiveEntry f = singleFile(hb, "f.txt");
            CorruptDataException cd = assertThrows(CorruptDataException.class, () -> hb.readBytes(f));
            String m = cd.getMessage();
            assertTrue(m.contains("bucket directory"), m);
            assertTrue(m.contains("does not exist"), m);
            assertTrue(m.contains("2048"), m);
        }
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] out = new byte[n];
        int i = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, i, p.length);
            i += p.length;
        }
        return out;
    }

    private static void rename(Path from, String to) throws IOException {
        Files.move(from, from.resolveSibling(to), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Small helpers for the gap test (kept out of the fixture to avoid a test->main dependency). */
    private static final class ByteBufferHelper {
        static byte[] hdr(int kind, int recsize, long total) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(64);
            bb.putInt(SynthArchive.MAGIC).putInt(kind).putInt(0).putInt(0).putInt(recsize)
                    .putInt((int) (total >>> 32)).putInt((int) (total & 0xFFFFFFFFL));
            return bb.array();
        }

        static byte[] concat(byte[] a, byte[] b) {
            byte[] out = new byte[a.length + b.length];
            System.arraycopy(a, 0, out, 0, a.length);
            System.arraycopy(b, 0, out, a.length, b.length);
            return out;
        }
    }
}