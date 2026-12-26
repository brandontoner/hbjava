package com.brandontoner.hbjava;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestoreDeltasTest {

    private static final DateTimeFormatter FOLDER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private static final long T1 = 1700000000L;
    private static final long T2 = T1 + 86400;
    private static final long T3 = T2 + 86400;

    private static String folder(long ts) {
        return FOLDER.format(Instant.ofEpochSecond(ts).atZone(ZoneId.systemDefault()));
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static SynthArchive.V v(long ts, String status, Map<String, List<byte[]>> files) {
        return new SynthArchive.V(files, ts, status, List.of("db_staging"));
    }

    /** The canonical 3-version archive: keep.txt never changes, chg.txt changes once, top.txt is deleted. */
    private static Path threeVersionArchive(Path tmp) throws Exception {
        return SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of(
                        "a/keep.txt", List.of(b("SAME")),
                        "a/chg.txt", List.of(b("V1")),
                        "top.txt", List.of(b("NEW1")))),
                v(T2, "Complete", Map.of(
                        "a/keep.txt", List.of(b("SAME")),
                        "a/chg.txt", List.of(b("V2")),
                        "b/new.txt", List.of(b("NEW2")))),
                v(T3, "Complete", Map.of(
                        "a/keep.txt", List.of(b("SAME")),
                        "a/chg.txt", List.of(b("V2")),
                        "b/new.txt", List.of(b("NEW2"))))));
    }

    @Test
    void extractsChangesOnlyAndSkipsLiveIdentical(@TempDir Path tmp) throws Exception {
        Path archive = threeVersionArchive(tmp);
        Path live = tmp.resolve("live");
        Files.createDirectories(live.resolve("a"));
        Files.write(live.resolve("a/keep.txt"), b("SAME")); // already matches the backup
        Files.write(live.resolve("a/chg.txt"), b("V0"));    // older than every backup version

        Path out = tmp.resolve("out");
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                out, List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false));

        // v1 (baseline): chg.txt differs from live -> extract; top.txt has no live copy -> extract;
        // keep.txt is live-identical -> skip
        Path f1 = out.resolve(folder(T1));
        assertEquals("V1", Files.readString(f1.resolve("db_staging/a/chg.txt")));
        assertEquals("NEW1", Files.readString(f1.resolve("db_staging/top.txt")));
        assertFalse(Files.exists(f1.resolve("db_staging/a/keep.txt")));

        // v2: chg.txt changed to V2 (live still V0) -> extract; b/new.txt is new -> extract
        Path f2 = out.resolve(folder(T2));
        assertEquals("V2", Files.readString(f2.resolve("db_staging/a/chg.txt")));
        assertEquals("NEW2", Files.readString(f2.resolve("db_staging/b/new.txt")));
        assertFalse(Files.exists(f2.resolve("db_staging/a/keep.txt")));

        // v3: nothing is new content-wise; chg/b-new were already extracted (self-dedup),
        // keep is live-identical -> no folder at all
        assertFalse(Files.exists(out.resolve(folder(T3))));

        RestoreDeltas.VersionStat s1 = r.versions().get(0);
        RestoreDeltas.VersionStat s2 = r.versions().get(1);
        RestoreDeltas.VersionStat s3 = r.versions().get(2);
        assertEquals(3, s1.candidates());
        assertEquals(2, s1.extracted());
        assertEquals(1, s1.skippedLive());
        assertEquals(0, s1.skippedSelfDup());
        assertEquals(3, s2.candidates());
        assertEquals(2, s2.extracted());
        assertEquals(1, s2.skippedLive());
        assertEquals(3, s3.candidates());
        assertEquals(0, s3.extracted());
        assertEquals(1, s3.skippedLive());
        assertEquals(2, s3.skippedSelfDup());
        assertEquals(4, r.totalExtracted());
        assertEquals(3, r.totalSkippedLive());
        assertEquals(2, r.totalSkippedSelfDup());
    }

    @Test
    void unmappedPrefixesAreNeverLiveDeduped(@TempDir Path tmp) throws Exception {
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("a/chg.txt", List.of(b("V1"))))));
        Path live = tmp.resolve("live");
        Files.createDirectories(live.resolve("a"));
        Files.write(live.resolve("a/chg.txt"), b("V1")); // identical to the backup file ...

        Path out = tmp.resolve("out");
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                out, List.of(new RestoreDeltas.LiveMap("db_staging/b", live)), // ... but not mapped
                null, null, false, false, true, false));

        // ... so it must still be extracted
        assertEquals("V1", Files.readString(
                out.resolve(folder(T1)).resolve("db_staging/a/chg.txt")));
        assertEquals(1, r.versions().get(0).extracted());
        assertEquals(0, r.versions().get(0).skippedLive());
    }

    @Test
    void dryRunWritesNothing(@TempDir Path tmp) throws Exception {
        Path archive = threeVersionArchive(tmp);
        Path out = tmp.resolve("out");
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                out, List.of(), null, null, true, false, true, false));

        assertFalse(Files.exists(out.resolve(folder(T1))));
        // no live map: every candidate of every version "would extract" (dry-run does not
        // track self-dedup hashes, since it never decodes to a digest)
        assertEquals(3, r.versions().get(0).extracted());
        assertEquals(9, r.totalExtracted());
    }

    @Test
    void selfDedupToggle(@TempDir Path tmp) throws Exception {
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("x.txt", List.of(b("DUP")))),
                v(T2, "Complete", Map.of("x.txt", List.of(b("DUP"))))));
        Path outOn = tmp.resolve("out-on");
        RestoreDeltas.run(archive, new RestoreDeltas.Options(
                outOn, List.of(), null, null, false, false, true, false));
        assertTrue(Files.exists(outOn.resolve(folder(T1)).resolve("db_staging/x.txt")));
        assertFalse(Files.exists(outOn.resolve(folder(T2)))); // same content, already extracted

        Path outOff = tmp.resolve("out-off");
        RestoreDeltas.run(archive, new RestoreDeltas.Options(
                outOff, List.of(), null, null, false, false, false, false));
        assertEquals("DUP", Files.readString(
                outOff.resolve(folder(T2)).resolve("db_staging/x.txt")));
    }

    @Test
    void largeFilesAreComparedAcrossBufferBoundaries(@TempDir Path tmp) throws Exception {
        // 200 KB files force several 64 KiB comparison iterations (the regression case:
        // the compare used to crash with fromIndex > toIndex once `off` passed 64 KiB)
        byte[] content = new byte[200_000];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i % 251);
        }
        byte[] diffLate = content.clone();
        diffLate[150_000] ^= 0x7F; // differs only after the second buffer boundary

        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of(
                        "same.bin", List.of(content),
                        "diff.bin", List.of(diffLate)))));
        Path live = tmp.resolve("live");
        Files.createDirectories(live);
        Files.write(live.resolve("same.bin"), content); // byte-identical to the backup
        Files.write(live.resolve("diff.bin"), content); // differs at byte 150000

        Path out = tmp.resolve("out");
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                out, List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false));

        RestoreDeltas.VersionStat s = r.versions().get(0);
        assertEquals(1, s.skippedLive());   // same.bin: identical across all boundaries
        assertEquals(1, s.extracted());    // diff.bin: mismatch found late -> extracted
        assertFalse(Files.exists(out.resolve(folder(T1)).resolve("db_staging/same.bin")));
        assertArrayEquals(diffLate, Files.readAllBytes(
                out.resolve(folder(T1)).resolve("db_staging/diff.bin")));
    }

    @Test
    void statThreadsKnobSizesThePoolWithoutChangingResults(@TempDir Path tmp) throws Exception {
        // The knob only sizes the prefetch pool; every dedup decision must come out
        // identical to a default-pool run (stats are memoized the same way either way).
        Path archive = threeVersionArchive(tmp);
        Path live = tmp.resolve("live");
        Files.createDirectories(live.resolve("a"));
        Files.write(live.resolve("a/keep.txt"), b("SAME")); // matches the backup -> skipped live
        Files.write(live.resolve("a/chg.txt"), b("V0"));    // older -> extracted

        RestoreDeltas.Result rd = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                tmp.resolve("out-default"), List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false));

        RestoreDeltas.Result rk = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                tmp.resolve("out-knob"), List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false, false,
                RestoreDeltas.CorruptPolicy.FAIL, null, 64, false));

        assertEquals(rd.totalExtracted(), rk.totalExtracted());
        assertEquals(rd.versions().size(), rk.versions().size());
        for (int i = 0; i < rd.versions().size(); i++) {
            assertEquals(rd.versions().get(i).extracted(), rk.versions().get(i).extracted());
            assertEquals(rd.versions().get(i).skippedLive(), rk.versions().get(i).skippedLive());
        }
    }

    @Test
    void fromSeedsAgainstPredecessor(@TempDir Path tmp) throws Exception {
        Path archive = threeVersionArchive(tmp);
        Path out = tmp.resolve("out");
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                out, List.of(), 2, 2, false, false, true, false));

        assertFalse(Files.exists(out.resolve(folder(T1))));
        assertFalse(Files.exists(out.resolve(folder(T3))));
        Path f2 = out.resolve(folder(T2));
        // keep.txt is unchanged content-wise but has no live copy here, so it is extracted once
        assertEquals("SAME", Files.readString(f2.resolve("db_staging/a/keep.txt")));
        assertEquals("V2", Files.readString(f2.resolve("db_staging/a/chg.txt")));
        assertEquals("NEW2", Files.readString(f2.resolve("db_staging/b/new.txt")));
        assertEquals(1, r.versions().size());
        assertEquals(3, r.versions().get(0).extracted());
    }

    @Test
    void trustsMatchingSizeAndMtimeUnlessExact(@TempDir Path tmp) throws Exception {
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("x.txt", List.of(b("SAME"))))));
        Path live = tmp.resolve("live");
        Files.createDirectories(live);
        Path lx = live.resolve("x.txt");
        Files.write(lx, b("DIFF")); // same size as the backup file, different content
        Files.setLastModifiedTime(lx, FileTime.from(Instant.ofEpochSecond(T1)));

        // Default: size+mtime match the live copy -> trusted, no byte scan, not extracted
        Path outTrust = tmp.resolve("out-trust");
        RestoreDeltas.Result rt = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                outTrust, List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false));
        assertEquals(1, rt.versions().get(0).skippedLive());
        assertEquals(0, rt.versions().get(0).extracted());
        assertFalse(Files.exists(outTrust.resolve(folder(T1)).resolve("db_staging/x.txt")));

        // --exact-live: the byte scan finds the mismatch -> extracted
        Path outExact = tmp.resolve("out-exact");
        RestoreDeltas.Result re = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                outExact, List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false, true));
        assertEquals(1, re.versions().get(0).extracted());
        assertEquals("SAME", Files.readString(
                outExact.resolve(folder(T1)).resolve("db_staging/x.txt")));
    }

    @Test
    void skipsIncompleteVersionsUnlessAllowed(@TempDir Path tmp) throws Exception {
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("x.txt", List.of(b("A")))),
                v(T2, "Running", Map.of("x.txt", List.of(b("B")))),
                v(T3, "Complete", Map.of("x.txt", List.of(b("B"))))));

        Path outDefault = tmp.resolve("out-default");
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                outDefault, List.of(), null, null, false, false, true, false));
        assertEquals(2, r.versions().size()); // v2 skipped
        assertFalse(Files.exists(outDefault.resolve(folder(T2))));

        Path outAll = tmp.resolve("out-all");
        RestoreDeltas.run(archive, new RestoreDeltas.Options(
                outAll, List.of(), null, null, false, true, true, false));
        assertEquals("B", Files.readString(
                outAll.resolve(folder(T2)).resolve("db_staging/x.txt")));
    }

    @Test
    void restartResumesCompletedVersions(@TempDir Path tmp) throws Exception {
        // A restarted run into the SAME output dir must skip the versions the first run already
        // completed (markers in .hbjava-state), leave the output untouched, and SAY why it wrote
        // nothing - a restore interrupted at version 400 of 500 should not re-walk 399.
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("x.txt", List.of(b("ONE")))),
                v(T2, "Complete", Map.of("x.txt", List.of(b("TWO"))))));
        Path out = tmp.resolve("out");
        RestoreDeltas.Options opts = new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, true, false);

        RestoreDeltas.Result r1 = RestoreDeltas.run(archive, opts);
        assertEquals("ONE", Files.readString(out.resolve(folder(T1)).resolve("db_staging/x.txt")));
        assertEquals("TWO", Files.readString(out.resolve(folder(T2)).resolve("db_staging/x.txt")));
        assertEquals(2, r1.totalExtracted());
        assertEquals(0, r1.resumedVersions());
        try (var files = Files.list(out.resolve(".hbjava-state"))) {
            assertEquals(2, files.count(), "one marker per completed version");
        }

        // restart into the SAME output dir: both versions are marked complete, so the run must
        // skip them - and SAY so
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        java.io.PrintStream original = System.out;
        RestoreDeltas.Result r2;
        System.setOut(new java.io.PrintStream(buf, true));
        try {
            r2 = RestoreDeltas.run(archive, opts);
        } finally {
            System.setOut(original);
        }
        String logged = buf.toString();
        assertEquals(2, r2.resumedVersions(), "both completed versions should resume");
        assertTrue(r2.versions().isEmpty(), "no version should be re-walked");
        assertEquals(0, r2.totalExtracted(), "nothing should be re-extracted on restart");
        assertEquals("ONE", Files.readString(out.resolve(folder(T1)).resolve("db_staging/x.txt")));
        assertEquals("TWO", Files.readString(out.resolve(folder(T2)).resolve("db_staging/x.txt")));
        // ... and the log explains it, so a restarted run is never silent about doing nothing
        assertTrue(logged.contains("resume:"), "resume skips should be logged");
        assertTrue(logged.contains("already restored"), "resume log should say why");
    }

    @Test
    void rewalkedVersionDoesNotRescanOutputHashes(@TempDir Path tmp) throws Exception {
        // Re-walks must NOT re-read already-extracted files to rebuild the self-dedup hash set
        // (that rescan read the whole output tree and dominated re-run time). Existing files are
        // trusted on size alone; the accepted cost is that content identical to something an
        // earlier run already extracted is written again under the version's folder - a duplicate
        // copy, never a wrong or missing file. keep.txt is byte-identical in both versions;
        // chg.txt changes. Losing v2's marker (a crash right before it landed) re-walks v2 only;
        // v1 stays resumed but is still read as v2's diff baseline.
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of(
                        "keep.txt", List.of(b("SAME")),
                        "chg.txt", List.of(b("V1")))),
                v(T2, "Complete", Map.of(
                        "keep.txt", List.of(b("SAME")),
                        "chg.txt", List.of(b("V2"))))));
        Path out = tmp.resolve("out");
        RestoreDeltas.Options opts = new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, true, false);

        RestoreDeltas.Result r1 = RestoreDeltas.run(archive, opts);
        assertEquals(3, r1.totalExtracted(), "v1 extracts 2, v2 extracts chg.txt only");
        assertEquals(1, r1.versions().get(1).skippedSelfDup(), "v2 keep.txt should self-dedup");
        assertFalse(Files.exists(out.resolve(folder(T2)).resolve("db_staging/keep.txt")),
                "keep.txt must not be in v2's folder after the first run");

        // Crash right before v2's marker landed: the next run re-walks v2 (v1 stays resumed)
        // without rescanning the output tree.
        Files.delete(out.resolve(".hbjava-state/v2.done"));
        RestoreDeltas.Result r2 = RestoreDeltas.run(archive, opts);
        assertEquals(1, r2.resumedVersions(), "v1 stays resumed");
        assertEquals(1, r2.versions().size());
        assertEquals(2, r2.versions().get(0).versionId());
        assertEquals(1, r2.totalExtracted(),
                "only the previously-deduped keep.txt is re-extracted; existing files are trusted");
        assertEquals(1, r2.versions().get(0).skippedExisting(),
                "v2 chg.txt should be recognised as already extracted");
        assertEquals(0, r2.versions().get(0).skippedSelfDup(),
                "no rescan means no cross-run dedup - keep.txt is written again");
        assertEquals("SAME", Files.readString(
                        out.resolve(folder(T2)).resolve("db_staging/keep.txt")),
                "the re-extracted copy must still be byte-correct");
        assertEquals("SAME", Files.readString(
                        out.resolve(folder(T1)).resolve("db_staging/keep.txt")),
                "the earlier run's copy must be untouched");
    }

    @Test
    void reprocessesWhenOptionsFingerprintChanges(@TempDir Path tmp) throws Exception {
        // A marker only authorizes a skip under the SAME options that wrote it: a different
        // --live mapping changes what a version's folder should contain, so every version
        // re-walks - and the new fingerprint round-trips for the run after that.
        // (self-dedup off here so every file lands in its own version's folder and the
        // re-walk assertions stay about skips, not dedup duplicates.)
        Path archive = threeVersionArchive(tmp);
        Path out = tmp.resolve("out");
        RestoreDeltas.Options plain = new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, false, false);
        RestoreDeltas.run(archive, plain);

        Path live = tmp.resolve("live");
        Files.createDirectories(live);
        RestoreDeltas.Options withLive = new RestoreDeltas.Options(
                out, List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, false, false);
        RestoreDeltas.Result r2 = RestoreDeltas.run(archive, withLive);
        assertEquals(0, r2.resumedVersions(),
                "markers written under different --live settings must not authorize a skip");
        assertEquals(3, r2.versions().size());
        assertEquals(0, r2.totalExtracted(), "run 1's files are on disk -> trusted by size");

        RestoreDeltas.Result r3 = RestoreDeltas.run(archive, withLive);
        assertEquals(3, r3.resumedVersions(), "the new fingerprint round-trips");
    }

    @Test
    void skippedPredecessorSeedsTheDiffBaseline(@TempDir Path tmp) throws Exception {
        // a.txt: 5 bytes in v1, 7 bytes in v2, and v3 pins it to v2's EXACT size+mtime (the
        // mtime override makes that expressible; SynthArchive's default stamps every file with
        // its version's timestamp, which would make it a candidate against ANY baseline).
        // Correct baseline for v3 is v2 -> a.txt unchanged -> v3 extracts nothing. A stale
        // baseline (v1's map: 5 bytes) would call a.txt changed and extract it. So this test
        // only passes if the RESUMED (skipped) v2 still had its database read as v3's baseline.
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("a.txt", List.of(b("AAAAA")))),
                v(T2, "Complete", Map.of("a.txt", List.of(b("AAAAAAA")))),
                new SynthArchive.V(Map.of("a.txt", List.of(b("AAAAAAA"))), T3, "Complete",
                        List.of("db_staging"), Map.of("a.txt", T2))));
        Path out = tmp.resolve("out");
        RestoreDeltas.Options opts = new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, true, false);

        RestoreDeltas.Result r1 = RestoreDeltas.run(archive, opts);
        assertEquals(3, r1.versions().size());
        assertEquals(0, r1.versions().get(2).extracted(),
                "v3's a.txt matches v2 exactly -> no candidates, nothing committed");
        String v3Folder = r1.versions().get(2).folder();
        assertFalse(Files.exists(out.resolve(v3Folder)),
                "a version with zero candidates creates no folder");

        // Crash right before v3's marker landed: the re-run must re-walk v3 against the REAL
        // predecessor (v2 - resumed, but read as the baseline), not against v1's stale map.
        Files.delete(out.resolve(".hbjava-state/v3.done"));
        RestoreDeltas.Result r2 = RestoreDeltas.run(archive, opts);
        assertEquals(2, r2.resumedVersions(), "v1 and v2 stay resumed");
        assertEquals(1, r2.versions().size());
        assertEquals(3, r2.versions().get(0).versionId());
        assertEquals(0, r2.versions().get(0).candidates(),
                "v3's baseline must be v2 (identical) - a stale v1 baseline would flag a.txt");
        assertEquals(0, r2.totalExtracted());
        assertFalse(Files.exists(out.resolve(v3Folder)), "still nothing to commit for v3");
    }

    @Test
    void forceIgnoresResumeMarkers(@TempDir Path tmp) throws Exception {
        // --force re-walks everything regardless of markers (markers are still rewritten).
        // self-dedup off so the re-walk assertions stay about skips, not dedup duplicates.
        Path archive = threeVersionArchive(tmp);
        Path out = tmp.resolve("out");
        RestoreDeltas.Options plain = new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, false, false);
        RestoreDeltas.run(archive, plain);

        RestoreDeltas.Options force = new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, false, false, false,
                RestoreDeltas.CorruptPolicy.FAIL, null, 0, true);
        RestoreDeltas.Result r = RestoreDeltas.run(archive, force);
        assertEquals(0, r.resumedVersions(), "--force must ignore every marker");
        assertEquals(3, r.versions().size(), "every version re-walks");
        assertEquals(0, r.totalExtracted(), "run 1's files are on disk -> still trusted by size");

        // The forced run rewrote the markers under the same fingerprint; a later normal run
        // resumes from them again.
        RestoreDeltas.Result r2 = RestoreDeltas.run(archive, plain);
        assertEquals(3, r2.resumedVersions());
    }

    @Test
    void dryRunIgnoresResumeMarkers(@TempDir Path tmp) throws Exception {
        // Dry-run's output must stay a pure function of the archive and the options: it neither
        // reads nor writes markers, so a preview never depends on mutable state on disk.
        Path archive = threeVersionArchive(tmp);
        Path out = tmp.resolve("out");
        RestoreDeltas.Options opts = new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, true, false);
        RestoreDeltas.run(archive, opts); // real run: markers land

        RestoreDeltas.Options dry = new RestoreDeltas.Options(
                out, List.of(), null, null, true, false, true, false);
        RestoreDeltas.Result rd = RestoreDeltas.run(archive, dry);
        assertEquals(0, rd.resumedVersions(), "dry-run must not resume off markers");
        assertEquals(3, rd.versions().size(), "dry-run walks every version");
        // and it wrote no new markers: the state dir is exactly the real run's
        try (var files = Files.list(out.resolve(".hbjava-state"))) {
            assertEquals(3, files.count());
        }
    }

    @Test
    void liveChecksAreLazyAndPerRun(@TempDir Path tmp) throws Exception {
        // No up-front walk of the live tree: each live counterpart is stat'd when a candidate
        // first needs it, and the cache lives for one run - a fresh run re-stats, so a live copy
        // that appears AFTER the first run must be recognised by the next one.
        Path live = tmp.resolve("live");
        Files.createDirectories(live);
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("x.txt", List.of(b("DATA"))))));

        // first run: no live copy yet -> extracted
        RestoreDeltas.Result r1 = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                tmp.resolve("out1"), List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false));
        assertEquals(1, r1.totalExtracted());
        assertEquals(0, r1.totalSkippedLive());

        // live copy appears (same bytes) after the fact; a fresh run must see it and skip
        Files.write(live.resolve("x.txt"), b("DATA"));
        RestoreDeltas.Result r2 = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                tmp.resolve("out2"), List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false));
        assertEquals(0, r2.totalExtracted(), "live-identical file should not be extracted");
        assertEquals(1, r2.totalSkippedLive(), "the new live copy should be recognised");
    }

    @Test
    void parallelLivePrefetchKeepsDedupDecisionsCorrect(@TempDir Path tmp) throws Exception {
        // One version means every file is a candidate, so the whole batch goes through the
        // parallel live-stat prefetch. Mix live-identical (byte-scan), size-mismatch and
        // no-live-copy counterparts: prefetching must not change any dedup decision.
        Path live = tmp.resolve("live");
        Files.createDirectories(live);
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of(
                        "a.txt", List.of(b("AAAA")),
                        "b.txt", List.of(b("BBBB")),
                        "c.txt", List.of(b("CCCC")),
                        "d.txt", List.of(b("DDDD"))))));
        Files.write(live.resolve("a.txt"), b("AAAA")); // identical -> live-skip (byte-scan)
        Files.write(live.resolve("c.txt"), b("XX"));   // different size -> extract
        Files.write(live.resolve("d.txt"), b("DDDD")); // identical -> live-skip (byte-scan)
        // b.txt deliberately has no live copy -> extract

        Path out = tmp.resolve("out");
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                out, List.of(new RestoreDeltas.LiveMap("db_staging", live)),
                null, null, false, false, true, false));

        assertEquals(2, r.totalExtracted(), "b (no live) and c (size differs) extract");
        assertEquals(2, r.totalSkippedLive(), "a and d match the live tree byte-for-byte");
        Path tsDir = out.resolve(folder(T1));
        assertEquals("BBBB", Files.readString(tsDir.resolve("db_staging/b.txt")));
        assertEquals("CCCC", Files.readString(tsDir.resolve("db_staging/c.txt")));
        assertFalse(Files.exists(tsDir.resolve("db_staging/a.txt")),
                "live-identical a must not be written");
        assertFalse(Files.exists(tsDir.resolve("db_staging/d.txt")),
                "live-identical d must not be written");
    }

    @Test
    void wholeFileDedupEntriesAreSkippedNotFatal(@TempDir Path tmp) throws Exception {
        // Real archives contain whole-file dedup entries: version_list rows with a NEGATIVE
        // off_virtual_file whose content lives whole in Pool/file_pool (brandon-nas_1.hbk has
        // config.dss with off_virtual_file = -59 - not the documented -1 sentinel). hbjava cannot
        // decode that blob yet, so the run must count + warn + continue instead of aborting: one
        // undecodable app-config file must not stop a multi-million-file restore.
        Path synth = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of(
                        "ok.txt", List.of(b("DATA")),
                        "cfg/config.dss", List.of(b("X"))))));
        // Rewrite the row to a negative off_virtual_file, exactly like a real whole-file dedup
        // entry. The guard must catch ANY negative value, not just -1.
        Path db = synth.resolve("Config/@Share/db_staging/1.db");
        try (java.sql.Connection c =
                     java.sql.DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
            c.prepareStatement("UPDATE version_list SET off_virtual_file = -59"
                            + " WHERE file_name = 'config.dss'")
                    .execute();
        }
        Path out = tmp.resolve("out");
        java.io.PrintStream realErr = System.err;
        java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
        RestoreDeltas.Result r;
        try {
            System.setErr(new java.io.PrintStream(errBuf, true));
            r = RestoreDeltas.run(synth,
                    new RestoreDeltas.Options(out, List.of(), null, null, false, false, true, false));
        } finally {
            System.setErr(realErr);
        }
        assertEquals(1, r.versions().get(0).skippedUnsupported(),
                "negative off_virtual_file must count as unsupported, not crash the run");
        assertEquals(1, r.versions().get(0).extracted(), "the chunked file still extracts");
        assertEquals(1, r.totalSkippedUnsupported());
        String warned = errBuf.toString(StandardCharsets.UTF_8);
        assertTrue(warned.contains("cfg/config.dss"), "warning must name the skipped file: " + warned);
        assertTrue(warned.contains("-59"), "warning must include the off_virtual_file value: " + warned);
        Path tsDir = out.resolve(folder(T1));
        assertEquals("DATA", Files.readString(tsDir.resolve("db_staging/ok.txt")));
        assertFalse(Files.exists(tsDir.resolve("db_staging/cfg/config.dss")),
                "the undecodable dedup entry must not produce a file");
    }

    @Test
    void sanitizeSegmentEscapesWindowsIllegalNames() {
        // The real crash: "Clue Crew? Nancy Drew? Shadow At Water's Edge (01|15|2020).mp4"
        // threw InvalidPathException on resolve - every Windows-illegal char must be escaped.
        assertEquals("Clue Crew%3F Nancy Drew%3F Shadow At Water's Edge (01%7C15%7C2020).mp4",
                RestoreDeltas.sanitizeSegment(
                        "Clue Crew? Nancy Drew? Shadow At Water's Edge (01|15|2020).mp4"));
        // every illegal char, one at a time
        assertEquals("a%3Cb%3Ec%3Ad%22e%5Cf%7Cg%3Fh%2Ai",
                RestoreDeltas.sanitizeSegment("a<b>c:d\"e\\f|g?h*i"));
        // control characters (tab, newline, DEL)
        assertEquals("tab%09here%0Anow%7F", RestoreDeltas.sanitizeSegment("tab\there\nnow\u007F"));
        // clean names pass through byte-identical - including a literal '%' - so output from
        // earlier runs is never renamed out from under an already-exists skip
        assertEquals("Die Hard (1988).4k.mkv", RestoreDeltas.sanitizeSegment("Die Hard (1988).4k.mkv"));
        assertEquals("report 2024.pdf", RestoreDeltas.sanitizeSegment("report 2024.pdf"));
        assertEquals("файл.txt", RestoreDeltas.sanitizeSegment("файл.txt"));
        assertEquals("100%done.txt", RestoreDeltas.sanitizeSegment("100%done.txt"));
        // '%' IS escaped when the segment is dirty (so %25 never decodes into an illegal char)
        assertEquals("a%7Cb%25c", RestoreDeltas.sanitizeSegment("a|b%c"));
        // trailing dots/spaces: Win32 silently strips them, so they must be escaped to keep
        // the on-disk name equal to the collision-map key
        assertEquals("foo%2E", RestoreDeltas.sanitizeSegment("foo."));
        assertEquals("foo%20", RestoreDeltas.sanitizeSegment("foo "));
        assertEquals("foo%2E%20", RestoreDeltas.sanitizeSegment("foo. "));
        // reserved device names (any case, any extension) get their first char escaped;
        // names that merely start with one are untouched
        assertEquals("%43ON.mp4", RestoreDeltas.sanitizeSegment("CON.mp4"));
        assertEquals("%63on.txt", RestoreDeltas.sanitizeSegment("con.txt"));
        assertEquals("%4EUL", RestoreDeltas.sanitizeSegment("NUL"));
        assertEquals("%43OM1", RestoreDeltas.sanitizeSegment("COM1"));
        assertEquals("%4CPT9.log", RestoreDeltas.sanitizeSegment("LPT9.log"));
        assertEquals("CONSOLE.txt", RestoreDeltas.sanitizeSegment("CONSOLE.txt"));
        assertEquals("AUX2.txt", RestoreDeltas.sanitizeSegment("AUX2.txt"));
        // sanitizePath handles the '/'-separated archive path segment by segment
        assertEquals("a/b%7Cc%3Fd/e.txt", RestoreDeltas.sanitizePath("a/b|c?d/e.txt"));
    }

    @Test
    void extractsWindowsIllegalNamesSanitized(@TempDir Path tmp) throws Exception {
        // Regression for InvalidPathException: Illegal char <|> - the real archive stores names
        // Windows cannot (the NAS is Linux); they must extract under escaped names, not crash.
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of(
                        "weird|name?.mp4", List.of(b("OK1")),
                        "sub/dir:colon.txt", List.of(b("OK2")),
                        "CON.txt", List.of(b("OK3"))))));
        Path out = tmp.resolve("out");
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, true, false));
        Path tsDir = out.resolve(folder(T1));
        assertEquals("OK1", Files.readString(tsDir.resolve("db_staging/weird%7Cname%3F.mp4")));
        assertEquals("OK2", Files.readString(tsDir.resolve("db_staging/sub/dir%3Acolon.txt")));
        assertEquals("OK3", Files.readString(tsDir.resolve("db_staging/%43ON.txt")));
        assertEquals(3, r.versions().get(0).extracted());
        assertEquals(0, r.totalRenamedCollisions());

        // Determinism: a re-run must map the same archive path to the same output path, so the
        // already-exists skip (size-only) recognises them instead of re-extracting. (Drop the
        // resume marker first so the re-run actually re-walks instead of skipping the version.)
        Files.delete(out.resolve(".hbjava-state/v1.done"));
        RestoreDeltas.Result r2 = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                out, List.of(), null, null, false, false, true, false));
        assertEquals(0, r2.totalExtracted(), "re-run must find the sanitized names already there");
        assertEquals(3, r2.totalSkippedExisting());
    }

    @Test
    void caseCollisionsAreRenamedNotOverwritten(@TempDir Path tmp) throws Exception {
        // Sanitization is injective per character, but NTFS is not case-sensitive: Same.txt and
        // same.txt cannot coexist. The second one must get a deterministic '~<hash>' name and a
        // warning naming both sources - never a silent overwrite of the first.
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of(
                        "Same.txt", List.of(b("AAA")),
                        "same.txt", List.of(b("BBB"))))));
        Path out = tmp.resolve("out");
        java.io.PrintStream realErr = System.err;
        java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
        RestoreDeltas.Result r;
        try {
            System.setErr(new java.io.PrintStream(errBuf, true));
            r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                    out, List.of(), null, null, false, false, true, false));
        } finally {
            System.setErr(realErr);
        }
        Path shareDir = out.resolve(folder(T1)).resolve("db_staging");
        List<Path> files;
        try (var s = Files.list(shareDir)) {
            files = s.toList();
        }
        assertEquals(2, files.size(), "both files must exist, under distinct names");
        List<String> names = files.stream().map(p -> p.getFileName().toString()).sorted().toList();
        long renamed = names.stream().filter(n -> n.contains("~")).count();
        assertEquals(1, renamed, "exactly one file gets the collision suffix: " + names);
        // the winner keeps its original (clean) name; the loser gets base~<8 hex chars>.txt
        String kept = names.stream().filter(n -> !n.contains("~")).findFirst().orElseThrow();
        assertTrue(kept.equalsIgnoreCase("same.txt"), "winner must keep the original name: " + names);
        String loser = names.stream().filter(n -> n.contains("~")).findFirst().orElseThrow();
        assertTrue(loser.matches("(?i)^same~[0-9a-f]{8}\\.txt$"),
                "loser must be same~<sha256-8>.txt, got: " + loser);
        // both contents must be present - nothing was overwritten
        List<String> contents = files.stream().sorted()
                .map(p -> {
                    try {
                        return Files.readString(p);
                    } catch (java.io.IOException e) {
                        throw new RuntimeException(e);
                    }
                })
                .sorted().toList();
        assertEquals(List.of("AAA", "BBB"), contents);
        assertEquals(2, r.versions().get(0).extracted());
        assertEquals(1, r.versions().get(0).renamedCollision());
        assertEquals(1, r.totalRenamedCollisions());
        String warned = errBuf.toString(StandardCharsets.UTF_8);
        assertTrue(warned.contains("path collision"), "collision must be warned about: " + warned);
        assertTrue(warned.contains("Same.txt") && warned.contains("same.txt"),
                "warning must name both sources: " + warned);
    }

    @Test
    void pathLimitProblemFlagsOverlongTargets() {
        // Pure string arithmetic; lengths are read back from the built paths, never
        // hand-computed (hand-counted segment lengths have burned this test twice).
        Path at = Path.of("root");
        for (int i = 0; i < 15; i++) {
            at = at.resolve("seg0123456789ab");
        }
        int len = at.toString().length();
        // Exactly at the limit is fine; one step over is not.
        assertNull(RestoreDeltas.pathLimitProblem(at, len));
        Path over = at.resolve("seg");
        int overLen = over.toString().length();
        assertEquals("total " + overLen + " > " + len, RestoreDeltas.pathLimitProblem(over, len));
        // ...unless the machine supports long paths.
        assertNull(RestoreDeltas.pathLimitProblem(over, 32000));
        // A normal path is fine anywhere.
        assertNull(RestoreDeltas.pathLimitProblem(Path.of("root", "a", "b.txt"), 259));
        // The per-component cap (255) is absolute - long-path support does not lift it.
        Path wideName = Path.of("root").resolve("x".repeat(256));
        assertEquals("component 256 > 255", RestoreDeltas.pathLimitProblem(wideName, 32000));
        assertEquals("component 256 > 255", RestoreDeltas.pathLimitProblem(wideName, 259));
    }

    @Test
    void skipsFilesWhoseTargetPathExceedsWindowsLimits(@TempDir Path tmp) throws Exception {
        // A single name component over NTFS's absolute 255-char cap cannot be restored to
        // Windows no matter what the machine does about long paths. The check is pure string
        // arithmetic, so this is deterministic on any OS: warn, count, carry on.
        String tooLongName = "L".repeat(260);
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of(
                        "ok.txt", List.of(b("fine")),
                        tooLongName, List.of(b("too big"))))));
        Path out = tmp.resolve("out");
        java.io.PrintStream realErr = System.err;
        java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
        RestoreDeltas.Result r;
        try {
            System.setErr(new java.io.PrintStream(errBuf, true));
            r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                    out, List.of(), null, null, false, false, true, false));
        } finally {
            System.setErr(realErr);
        }
        assertEquals(1, r.versions().get(0).skippedTooLong());
        assertEquals(1, r.totalExtracted(), "the well-behaved file must still extract");
        assertEquals("fine", Files.readString(out.resolve(folder(T1)).resolve("db_staging/ok.txt")));
        String warned = errBuf.toString(StandardCharsets.UTF_8);
        assertTrue(warned.contains("path-length limit"), "skip must be warned about: " + warned);
        assertTrue(warned.contains(tooLongName), "warning must name the file: " + warned);
    }

    @Test
    void danglingFileChunkShardAbortsOrFailOrSkipsWithContext(@TempDir Path tmp) throws Exception {
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("docs/readme.txt", List.of(b("x".repeat(5000)))))));
        // Keep the shard scan satisfied with an empty second shard dir, then hide the real one:
        // every pointer in the archive now dangles at shard 1, which the archive no longer has.
        Path config = archive.resolve("Config");
        Files.createDirectory(config.resolve("file_chunk2.index"));
        Files.move(config.resolve("file_chunk1.index"), config.resolve("file_chunk1.index.off"));

        // FAIL (default): abort, and the error names the file, the raw pointer it held and the
        // shard ids the archive does have - diagnosable from the log alone, no re-probing.
        CorruptDataException cd = assertThrows(CorruptDataException.class,
                () -> RestoreDeltas.run(archive, new RestoreDeltas.Options(
                        tmp.resolve("out-fail"), List.of(), null, null, false, false, true,
                        false, false, RestoreDeltas.CorruptPolicy.FAIL)));
        String m = cd.getMessage();
        assertTrue(m.contains("db_staging/docs/readme.txt"), m);
        assertTrue(m.contains("no file_chunk1.index"), m);
        assertTrue(m.contains("pointer 0x"), m);
        assertTrue(m.contains("[2]"), m);

        // SKIP: counted and carried on instead of killing the whole restore.
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                tmp.resolve("out-skip"), List.of(), null, null, false, false, true,
                false, false, RestoreDeltas.CorruptPolicy.SKIP));
        assertEquals(1, r.totalSkippedCorrupt());
        assertEquals(0, r.totalExtracted());
    }

    @Test
    void chunkPointingAtMissingBucketDirAbortsOrFailOrSkipsWithContext(@TempDir Path tmp) throws Exception {
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                v(T1, "Complete", Map.of("docs/readme.txt", List.of(b("x".repeat(5000)))))));
        // Corrupt the single chunk_index record's bid so it decodes to bucket 2048, whose bucket
        // directory (Pool/0/1) the archive does not have - the damaged-metadata case that used to
        // surface as a bare NoSuchFileException, fatal even under --on-corrupt skip. Record 0 is at
        // file offset 64; the bid is the big-endian i32 at record offset 1.
        Path ci = archive.resolve("Pool").resolve("chunk_index").resolve("0.idx");
        byte[] raw = Files.readAllBytes(ci);
        int bidOff = 64 + 1;
        raw[bidOff] = 0;
        raw[bidOff + 1] = 0;
        raw[bidOff + 2] = 8; // 2048 big-endian -> dir 2048 >> 11 = 1, which the archive lacks
        raw[bidOff + 3] = 0;
        Files.write(ci, raw);

        // FAIL (default): abort, and the error names the file and the missing bucket directory.
        CorruptDataException cd = assertThrows(CorruptDataException.class,
                () -> RestoreDeltas.run(archive, new RestoreDeltas.Options(
                        tmp.resolve("out-fail"), List.of(), null, null, false, false, true,
                        false, false, RestoreDeltas.CorruptPolicy.FAIL)));
        String m = cd.getMessage();
        assertTrue(m.contains("docs/readme.txt"), m);
        assertTrue(m.contains("bucket directory"), m);
        assertTrue(m.contains("does not exist"), m);

        // SKIP: counted and carried on instead of killing the whole restore - the
        // --on-corrupt skip path a bare NoSuchFileException never reached.
        RestoreDeltas.Result r = RestoreDeltas.run(archive, new RestoreDeltas.Options(
                tmp.resolve("out-skip"), List.of(), null, null, false, false, true,
                false, false, RestoreDeltas.CorruptPolicy.SKIP));
        assertEquals(1, r.totalSkippedCorrupt());
        assertEquals(0, r.totalExtracted());
    }

    @Test
    void teeOutputStreamWritesToBothSinks() throws Exception {
        java.io.ByteArrayOutputStream sa = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream sb = new java.io.ByteArrayOutputStream();
        byte[] payload = b("hello\nworld\n");
        byte[] expected = new byte[payload.length + 2];
        System.arraycopy(payload, 0, expected, 0, payload.length);
        expected[payload.length] = '!';
        expected[payload.length + 1] = payload[0];
        try (RestoreDeltas.TeeOutputStream tee = new RestoreDeltas.TeeOutputStream(sa, sb)) {
            tee.write(payload);
            tee.write('!');
            tee.write(payload, 0, 1);
            tee.flush();
        }
        assertArrayEquals(expected, sa.toByteArray());
        assertArrayEquals(expected, sb.toByteArray());
    }

    @Test
    void timestampedOutputStreamStampsEachLine() throws Exception {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try (RestoreDeltas.TimestampedOutputStream ts = new RestoreDeltas.TimestampedOutputStream(buf)) {
            // the second line is multi-byte UTF-8: only the ASCII stamp is added, the line's
            // own bytes must pass through untouched.
            ts.write(b("hello\ncaf\u00e9\n"));
            ts.flush();
        }
        String[] lines = buf.toString(StandardCharsets.UTF_8).split("\n", -1);
        String stamp = "\\[\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\] ";
        assertEquals(3, lines.length, "two lines + trailing empty from the final newline");
        assertTrue(lines[0].matches(stamp + "hello"), lines[0]);
        assertTrue(lines[1].matches(stamp + "caf\u00e9"), lines[1]);
        assertEquals("", lines[2]);
    }

    @Test
    void timestampedOutputStreamStampsMultiChunkLineOnce() throws Exception {
        // printf-style writes arrive in chunks with flushes between them; the whole line must
        // still get exactly ONE stamp, not one per chunk (regression: flush() used to force
        // each partial chunk out with its own stamp, shredding formatted lines mid-line).
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try (RestoreDeltas.TimestampedOutputStream ts = new RestoreDeltas.TimestampedOutputStream(buf)) {
            ts.write(b("part1 "));
            ts.flush();
            ts.write(b("part2 "));
            ts.flush();
            ts.write(b("part3\n"));
            ts.flush();
            String out = buf.toString(StandardCharsets.UTF_8);
            String[] lines = out.split("\n", -1);
            assertEquals(2, lines.length, out);
            assertTrue(lines[0].matches("^\\[\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\] part1 part2 part3"), lines[0]);
            assertEquals("", lines[1]);
        }
    }

    @Test
    void timestampedOutputStreamCloseEmitsTrailingPartialLine() throws Exception {
        // A partial line left in the buffer at close() is emitted (stamped, no newline added).
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        RestoreDeltas.TimestampedOutputStream ts = new RestoreDeltas.TimestampedOutputStream(buf);
        ts.write(b("partial"));
        ts.close();
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.matches("^\\[\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\] partial$"), out);
        assertFalse(out.contains("\n"), "a trailing partial line must not gain a newline");
    }

    @Test
    void mainTeesTimestampedLinesIntoLogFile(@TempDir Path tmp) throws Exception {
        Path archive = SynthArchive.build(tmp.resolve("arc"), List.of(
                new SynthArchive.V(Map.of(
                        "a/keep.txt", List.of(b("SAME")),
                        "a/chg.txt", List.of(b("V1"))))));
        Path out = tmp.resolve("out");
        // A successful main() run tees stdout/stderr into <out>/hbjava.log and stamps every line
        // with [HH:mm:ss.SSS]; it returns normally (exitCode 0, no System.exit) on success.
        RestoreDeltas.main(new String[] {"--out", out.toString(), archive.toString(), "--verbose"});
        String log = Files.readString(out.resolve("hbjava.log"));
        assertTrue(log.contains("total:"), "run total should be logged");
        String stamp = "^\\[\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\] ";
        int stamped = 0;
        for (String line : log.split("\r?\n")) {
            if (line.isEmpty()) {
                continue;
            }
            assertTrue(line.matches(stamp + ".*"), "every log line should be stamped: " + line);
            stamped++;
        }
        assertTrue(stamped > 1, "log should hold the run header plus per-version/per-file lines");
    }
}