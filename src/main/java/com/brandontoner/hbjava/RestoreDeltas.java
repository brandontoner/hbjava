package com.brandontoner.hbjava;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Delta restore: extract, per backup version, only the files that changed since the previous
 * version and that are not already present in a mapped live directory.
 *
 * <p>For every version {@code V} (chronological) and every share, {@code V}'s file list is
 * compared against {@code V-1}'s: a file is a <em>candidate</em> when it is new, or when its
 * size or mtime differs. (Hyper Backup rewrites chunk-list offsets and ctimes for untouched
 * files whenever it regenerates the metadata index, so those fields are deliberately NOT part
 * of the change test - on a real archive they flag ~40% of the tree every version.) Each
 * candidate is then checked against a one-time snapshot of the live copy: when the live file's
 * size AND mtime match the backup's, it is skipped without reading any bytes (rsync quick-check
 * semantics); otherwise - or with {@code --exact-live} - a parallel byte scan stops at the first
 * mismatch. A size mismatch alone is conclusive, so those files are extracted without a scan.
 * With self-dedup on (the default), a candidate whose content was already extracted at an
 * earlier version is skipped too, so every distinct file lands in exactly one timestamp folder.
 *
 * <p>Output layout: {@code <out>/<timestamp>/<share>/<path>}, where {@code <timestamp>} is the
 * version time as {@code yyyy-MM-dd_HH-mm-ss} in the local zone ({@code version-<id>} when the
 * archive records no timestamp). Files deleted in a version are not represented in the output -
 * this extracts content, it does not mirror deletions. Unchanged files appear only in the
 * version where they last changed; the first processed version is the baseline and contains
 * everything that is not already live.
 *
 * <pre>
 * usage: restore-deltas --out DIR &lt;archive.hbk&gt; [options]
 *   --out DIR              required; output root
 *   --live PREFIX=DIR      repeatable; archive paths under PREFIX (e.g. {@code homes/brandon})
 *                          are compared against a snapshot of DIR; files outside every prefix
 *                          are never live-deduped
 *   --from N, --to N       inclusive version-id range (default: every version)
 *   --dry-run              count what would be extracted, write nothing
 *   --allow-incomplete     also process versions whose status is not "Complete"
 *   --no-self-dedup        re-extract content already extracted at an earlier version
 *   --exact-live           never trust size+mtime alone; byte-scan every same-size candidate
 *   --verbose              one line per file
 *   --on-corrupt fail|skip what to do when the archive's checksums disagree with the data:
 *                          fail (default) aborts the run with a stack trace; skip logs the
 *                          file and continues (counted as corrupt-skipped)
 * </pre>
 */
public final class RestoreDeltas {

    private static final DateTimeFormatter FOLDER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    /** One {@code --live PREFIX=DIR} mapping: archive paths under {@code prefix} vs a live dir. */
    public record LiveMap(String prefix, Path liveDir) {
        public LiveMap {
            String p = prefix;
            while (p.startsWith("/")) {
                p = p.substring(1);
            }
            while (p.endsWith("/")) {
                p = p.substring(0, p.length() - 1);
            }
            prefix = p;
        }

        /** The live path for an archive path ({@code share/rel}), or {@code null} when unmapped. */
        public Path livePath(String archivePath) {
            if (archivePath.equals(prefix) || archivePath.startsWith(prefix + "/")) {
                return liveDir.resolve(archivePath.substring(prefix.length() + 1));
            }
            return null;
        }
    }

    /** Live-copy state for one archive path, from the snapshot walk: size + mtime (seconds). */
    public record LiveState(long size, long mtimeSec) {
    }

    /** What to do when the archive's own checksums disagree with the data. */
    public enum CorruptPolicy {
        /** Abort the run with a stack trace (the default). */
        FAIL,
        /** Log the file, count it as corrupt-skipped, and carry on. */
        SKIP
    }

    /** Tool options; see the usage block above. */
    public record Options(
            Path out,
            List<LiveMap> liveMaps,
            Integer fromVersion,
            Integer toVersion,
            boolean dryRun,
            boolean allowIncomplete,
            boolean selfDedup,
            boolean verbose,
            boolean exactLive,
            CorruptPolicy onCorrupt) {

        public Options {
            liveMaps = liveMaps == null ? List.of() : List.copyOf(liveMaps);
            onCorrupt = onCorrupt == null ? CorruptPolicy.FAIL : onCorrupt;
        }

        /** Options without an explicit corrupt policy (defaults to {@link CorruptPolicy#FAIL}). */
        public Options(Path out, List<LiveMap> liveMaps, Integer fromVersion, Integer toVersion,
                       boolean dryRun, boolean allowIncomplete, boolean selfDedup, boolean verbose,
                       boolean exactLive) {
            this(out, liveMaps, fromVersion, toVersion, dryRun, allowIncomplete, selfDedup, verbose,
                    exactLive, CorruptPolicy.FAIL);
        }

        /** Options without an exact-live flag (trusts size+mtime for the live check). */
        public Options(Path out, List<LiveMap> liveMaps, Integer fromVersion, Integer toVersion,
                       boolean dryRun, boolean allowIncomplete, boolean selfDedup, boolean verbose) {
            this(out, liveMaps, fromVersion, toVersion, dryRun, allowIncomplete, selfDedup, verbose,
                    false, CorruptPolicy.FAIL);
        }
    }

    /** What one version contributed to the output. */
    public record VersionStat(
            int versionId,
            Long timestamp,
            String folder,
            int candidates,
            int extracted,
            int skippedLive,
            int skippedSelfDup,
            int skippedUnsupported,
            int skippedCorrupt,
            long bytes) {
    }

    /** The whole run: one stat per processed version, in processing order, plus the number of
     *  chunks recovered despite a bad bucket-index CRC32 (MD5-verified; see {@link HyperBackup}).
     *  A non-zero count means the archive has damaged index records, not that extraction failed. */
    public record Result(List<VersionStat> versions, long recoveredChunks) {
        public Result(List<VersionStat> versions) {
            this(versions, 0);
        }

        public int totalExtracted() {
            return versions.stream().mapToInt(VersionStat::extracted).sum();
        }

        public int totalSkippedLive() {
            return versions.stream().mapToInt(VersionStat::skippedLive).sum();
        }

        public int totalSkippedSelfDup() {
            return versions.stream().mapToInt(VersionStat::skippedSelfDup).sum();
        }

        public int totalSkippedCorrupt() {
            return versions.stream().mapToInt(VersionStat::skippedCorrupt).sum();
        }

        public long totalBytes() {
            return versions.stream().mapToLong(VersionStat::bytes).sum();
        }
    }

    private RestoreDeltas() {
    }

    public static void main(String[] args) {
        Options opts;
        Path archive;
        try {
            Parsed p = parseArgs(args);
            opts = p.opts;
            archive = p.archive;
        } catch (RuntimeException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(2);
            return;
        }
        try {
            Result r = run(archive, opts);
            for (VersionStat s : r.versions()) {
                System.out.printf("v%-4d %s  candidates=%d extracted=%d live-skip=%d selfdup-skip=%d%s%s%n",
                        s.versionId(), s.folder(), s.candidates(), s.extracted(),
                        s.skippedLive(), s.skippedSelfDup(),
                        s.skippedCorrupt() > 0 ? "  CORRUPT-SKIP=" + s.skippedCorrupt() : "",
                        s.bytes() > 0 ? "  " + humanBytes(s.bytes()) : "");
            }
            System.out.printf("total: %d versions, %d extracted, %d live-skipped, %d selfdup-skipped, "
                            + "%d corrupt-skipped, %s%n",
                    r.versions().size(), r.totalExtracted(), r.totalSkippedLive(),
                    r.totalSkippedSelfDup(), r.totalSkippedCorrupt(), humanBytes(r.totalBytes()));
            if (r.recoveredChunks() > 0) {
                System.out.printf("note: recovered %d chunk(s) despite bad bucket-index CRC32 "
                                + "(MD5-verified; the archive has damaged index records, but the "
                                + "extracted data is correct)%n",
                        r.recoveredChunks());
            }
        } catch (HbkException e) {
            System.err.println("error: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        } catch (Exception e) {
            System.err.println("error: " + e);
            e.printStackTrace();
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------ core

    /** Run the delta restore. Writes under {@code opts.out()} unless {@code dryRun}. */
    public static Result run(Path archive, Options opts) throws IOException {
        for (LiveMap m : opts.liveMaps()) {
            if (!Files.isDirectory(m.liveDir())) {
                throw new HbkException("live dir does not exist: " + m.liveDir());
            }
        }
        Map<String, LiveState> snapshot = opts.liveMaps().isEmpty()
                ? Map.of()
                : snapshotLive(opts.liveMaps());
        if (!opts.liveMaps().isEmpty()) {
            progress(String.format("live snapshot: %d files from %d mapping(s)",
                    snapshot.size(), opts.liveMaps().size()));
        }
        List<VersionStat> stats = new ArrayList<>();
        Set<String> extractedHashes = new HashSet<>();
        long recovered = 0;
        try (HyperBackup hb = HyperBackup.open(archive)) {
            List<BackupVersion> vs = new ArrayList<>(hb.versions());
            vs.sort((a, b) -> {
                long ta = a.timestamp() == null ? Long.MIN_VALUE : a.timestamp();
                long tb = b.timestamp() == null ? Long.MIN_VALUE : b.timestamp();
                int c = Long.compare(ta, tb);
                return c != 0 ? c : Integer.compare(a.id(), b.id());
            });
            // Seed the per-share "previous version" maps from the last version before --from,
            // so the first processed version diffs against its real predecessor.
            int seedId = -1;
            if (opts.fromVersion() != null) {
                for (BackupVersion v : vs) {
                    if (v.id() < opts.fromVersion()) {
                        seedId = v.id();
                    }
                }
            }
            Set<String> usedFolders = new HashSet<>();
            Map<String, Map<String, ArchiveEntry>> prevByShare = new HashMap<>();
            List<String> shares = hb.shares();
            for (BackupVersion v : vs) {
                if (opts.fromVersion() != null && v.id() < opts.fromVersion()) {
                    if (v.id() != seedId) {
                        continue;
                    }
                    // seed pass: build the maps, extract nothing
                    for (String share : shares) {
                        if (hb.shareVersions(share).contains(v.id())) {
                            prevByShare.put(share, fileMap(hb.entries(share, v.id())));
                        }
                    }
                    continue;
                }
                if (opts.toVersion() != null && v.id() > opts.toVersion()) {
                    continue;
                }
                if (!opts.allowIncomplete() && Boolean.FALSE.equals(v.complete())) {
                    System.err.printf("warning: skipping version %d (status '%s'; --allow-incomplete to force)%n",
                            v.id(), v.status());
                    continue;
                }
                String folder = uniqueFolder(v, usedFolders);
                stats.add(processVersion(hb, v, folder, opts, extractedHashes, prevByShare, shares,
                        snapshot));
            }
            recovered = hb.recoveredChunks();
        }
        // best effort: remove the staging dir if every file was committed (or nothing was run)
        try {
            Files.deleteIfExists(opts.out().resolve(".staging"));
        } catch (IOException ignored) {
            // non-empty staging dir means the run was interrupted; leave it for inspection
        }
        return new Result(stats, recovered);
    }

    private static VersionStat processVersion(HyperBackup hb, BackupVersion v, String folder,
                                              Options opts, Set<String> extractedHashes,
                                              Map<String, Map<String, ArchiveEntry>> prevByShare,
                                              List<String> shares,
                                              Map<String, LiveState> snapshot) throws IOException {
        Path tsDir = opts.out().resolve(folder);
        VersionAgg agg = new VersionAgg();
        long versionStart = System.nanoTime();
        for (String share : shares) {
            if (!hb.shareVersions(share).contains(v.id())) {
                continue; // share absent from this version
            }
            long tList = System.nanoTime();
            List<ArchiveEntry> entries = hb.entries(share, v.id());
            Map<String, ArchiveEntry> cur = fileMap(entries);
            Map<String, ArchiveEntry> prev = prevByShare.get(share);
            int shareCands = 0;
            for (Map.Entry<String, ArchiveEntry> e : cur.entrySet()) {
                ArchiveEntry old = prev == null ? null : prev.get(e.getKey());
                ArchiveEntry curE = e.getValue();
                // Change test = size + mtime only. Hyper Backup rewrites off_virtual_file (and
                // ctime) for untouched files when it regenerates the metadata index - on a real
                // archive that flagged ~449k of 766k files between two consecutive versions -
                // so those fields must not drive the delta.
                if (old != null && old.size() == curE.size() && old.mtimeSec() == curE.mtimeSec()) {
                    continue; // untouched since the previous version
                }
                shareCands++;
                agg.candidates++;
                processFile(hb, curE, tsDir, opts, extractedHashes, agg, v.id(), snapshot);
                if (agg.candidates % 2000 == 0) {
                    progress(String.format("  ... %d candidates processed (%.0fs elapsed)",
                            agg.candidates, (System.nanoTime() - versionStart) / 1e9));
                }
            }
            prevByShare.put(share, cur);
            progress(String.format("[%s] %s: %d entries listed in %.1fs, %d candidates",
                    folder, share, entries.size(), (System.nanoTime() - tList) / 1e9, shareCands));
        }
        return new VersionStat(v.id(), v.timestamp(), folder, agg.candidates, agg.extracted,
                agg.skippedLive, agg.skippedSelfDup, agg.skippedUnsupported, agg.skippedCorrupt,
                agg.bytes);
    }

    /** Progress lines go to stdout and flush immediately (long runs are watched via logs). */
    private static void progress(String line) {
        System.out.println(line);
        System.out.flush();
    }

    /** Files only, keyed by share-relative path (directories are created on demand). */
    private static Map<String, ArchiveEntry> fileMap(List<ArchiveEntry> entries) {
        Map<String, ArchiveEntry> out = new HashMap<>();
        for (ArchiveEntry e : entries) {
            if (e.isFile()) {
                out.put(e.path(), e);
            }
        }
        return out;
    }

    private static void processFile(HyperBackup hb, ArchiveEntry e, Path tsDir, Options opts,
                                    Set<String> extractedHashes, VersionAgg agg, int versionId,
                                    Map<String, LiveState> snapshot) throws IOException {
        Long ovf = e.virtualFileOffset();
        if (ovf == null || ovf == -1) {
            agg.skippedUnsupported++;
            System.err.printf("warning: %s/%s has no chunk list (whole-file dedup, unsupported)%n",
                    e.share(), e.path());
            return;
        }
        String archivePath = e.share() + "/" + e.path();
        LiveState ls = snapshot.get(archivePath);
        if (ls != null) {
            boolean sizeMatch = ls.size() == e.size();
            if (sizeMatch && !opts.exactLive() && ls.mtimeSec() == e.mtimeSec()) {
                // Same size AND same mtime: the live copy is this file (rsync quick-check
                // semantics). Skip without reading a byte - the common case for untouched files.
                agg.skippedLive++;
                if (opts.verbose()) {
                    System.out.println("skip (live-identical, size+mtime): " + archivePath);
                }
                return;
            }
            if (sizeMatch) {
                // Same size but mtime differs (or --exact-live): settle it with a byte scan.
                Path live = livePathFor(opts.liveMaps(), archivePath);
                if (live != null && identicalToLive(hb, e, live)) {
                    agg.skippedLive++;
                    if (opts.verbose()) {
                        System.out.println("skip (live-identical, byte-scan): " + archivePath);
                    }
                    return;
                }
            }
            // size differs (conclusive) or the scan found a mismatch: fall through and extract.
        }
        if (opts.dryRun()) {
            agg.extracted++; // in dry-run, "extracted" counts what would be written
            agg.bytes += e.size();
            if (opts.verbose()) {
                System.out.printf("would extract: %s (%s)%n", archivePath, humanBytes(e.size()));
            }
            return;
        }
        // Extract to a staging file first: the timestamp folder is only created once a file is
        // actually committed, so versions whose every candidate got deduped leave no empty dirs.
        Path staging = opts.out().resolve(".staging");
        Files.createDirectories(staging);
        Path staged = staging.resolve(archivePath.replace('/', '_') + ".part");
        byte[] hash;
        try (OutputStream raw = Files.newOutputStream(staged);
             HashingOutputStream hos = new HashingOutputStream(raw)) {
            hb.extract(e, hos);
            hash = hos.digest();
        } catch (CorruptDataException cd) {
            // The archive's own checksums disagree with the data (damaged pool/index, or a
            // bad sector on the source disk). FAIL aborts with version+file context and the
            // original stack trace; SKIP logs the file and carries on.
            Files.deleteIfExists(staged);
            if (opts.onCorrupt() == CorruptPolicy.SKIP) {
                agg.skippedCorrupt++;
                progress("CORRUPT (skipped): version " + versionId + " " + archivePath
                        + " [" + cd.getMessage() + "]");
                return;
            }
            throw new CorruptDataException(
                    "version " + versionId + ", file " + archivePath + ": " + cd.getMessage(), cd);
        }
        if (opts.selfDedup() && !extractedHashes.add(HexFormat.of().formatHex(hash))) {
            Files.deleteIfExists(staged);
            agg.skippedSelfDup++;
            if (opts.verbose()) {
                System.out.println("skip (content already extracted): " + archivePath);
            }
            return;
        }
        Path target = tsDir.resolve(e.share()).resolve(e.path());
        Files.createDirectories(target.getParent());
        Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        agg.extracted++;
        agg.bytes += e.size();
        if (opts.verbose()) {
            System.out.printf("extracted: %s (%s)%n", archivePath, humanBytes(e.size()));
        }
    }

    /**
     * True when the backup file and the live file are byte-identical: sizes must match (checked
     * here), then both streams are compared in parallel, stopping at the first mismatch. A live
     * file that cannot be read, or that vanished, counts as "not identical".
     */
    private static boolean identicalToLive(HyperBackup hb, ArchiveEntry e, Path live) {
        if (e.size() == 0) {
            try {
                return Files.size(live) == 0;
            } catch (IOException gone) {
                return false;
            }
        }
        try {
            long liveSize = Files.size(live);
            if (liveSize != e.size()) {
                return false;
            }
        } catch (IOException gone) {
            return false;
        }
        try (InputStream in = Files.newInputStream(live)) {
            ComparatorStream cmp = new ComparatorStream(in);
            try {
                hb.extract(e, cmp);
            } catch (MismatchException mismatch) {
                return false;
            }
            return true; // extract() guarantees the backup side produced exactly e.size() bytes
        } catch (IOException readFailed) {
            return false;
        }
    }

    /**
     * Walk each mapped live directory once and record {@code (size, mtime_sec)} for every file,
     * keyed by archive path ({@code PREFIX/rel}). Sidecar subtrees ({@code @eaDir},
     * {@code *@SynoEAStream}, {@code *@SynoResource}) are pruned, mirroring {@link EntryTree}.
     * Per-file stats run on a parallel stream; entries that vanish or cannot be read are simply
     * left absent (treated as "no live copy", so they get extracted).
     */
    private static Map<String, LiveState> snapshotLive(List<LiveMap> maps) throws IOException {
        Map<String, LiveState> snap = new ConcurrentHashMap<>();
        for (LiveMap m : maps) {
            Path root = m.liveDir();
            List<Path> files = new ArrayList<>();
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && Fs.isSidecar(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!Fs.isSidecar(file.getFileName().toString())) {
                        files.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE; // unreadable entry: treat as absent
                }
            });
            String prefix = m.prefix();
            files.parallelStream().forEach(p -> {
                try {
                    BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    snap.put(prefix + "/" + rel,
                            new LiveState(a.size(),
                                    a.lastModifiedTime().toInstant().getEpochSecond()));
                } catch (IOException gone) {
                    // vanished or unreadable between walk and stat: leave absent
                }
            });
        }
        return snap;
    }

    private static Path livePathFor(List<LiveMap> maps, String archivePath) {
        for (LiveMap m : maps) {
            Path p = m.livePath(archivePath);
            if (p != null) {
                return p;
            }
        }
        return null;
    }

    private static String uniqueFolder(BackupVersion v, Set<String> used) {
        String base = v.timestamp() == null
                ? "version-" + v.id()
                : FOLDER.format(Instant.ofEpochSecond(v.timestamp()).atZone(ZoneId.systemDefault()));
        if (used.add(base)) {
            return base;
        }
        String fallback = base + "-v" + v.id();
        used.add(fallback);
        return fallback;
    }

    /** Mutable per-version counters. */
    private static final class VersionAgg {
        int candidates;
        int extracted;
        int skippedLive;
        int skippedSelfDup;
        int skippedUnsupported;
        int skippedCorrupt;
        long bytes;
    }

    static String humanBytes(long n) {
        if (n < 1024) {
            return n + " B";
        }
        String[] units = {"KiB", "MiB", "GiB", "TiB"};
        double v = n;
        int u = -1;
        while (v >= 1024 && u < units.length - 1) {
            v /= 1024;
            u++;
        }
        return String.format("%.1f %s", v, units[u]);
    }

    // ------------------------------------------------------------------ streams

    /** Unwinds {@link #identicalToLive} early when backup and live bytes diverge. */
    private static final class MismatchException extends IOException {
        MismatchException(long offset) {
            super("backup and live content differ at byte " + offset);
        }
    }

    /** Compares whatever is written to it against a live file, byte for byte, until a mismatch. */
    private static final class ComparatorStream extends OutputStream {
        private final InputStream in;
        private final byte[] buf = new byte[1 << 16];
        private long pos;

        ComparatorStream(InputStream in) {
            this.in = in;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (off < 0 || len < 0 || off + len > b.length) {
                throw new IllegalArgumentException(
                        "bad write range: off=" + off + ", len=" + len
                                + ", array length=" + b.length);
            }
            while (len > 0) {
                int n = Math.min(len, buf.length);
                int got = in.read(buf, 0, n);
                if (got <= 0) {
                    // live file ended before the backup did (or a zero-read): not identical
                    throw new MismatchException(pos);
                }
                if (!Arrays.equals(buf, 0, got, b, off, off + got)) {
                    throw new MismatchException(pos);
                }
                pos += got;
                off += got;
                len -= got;
            }
        }
    }

    /** SHA-256 of everything written through it. */
    private static final class HashingOutputStream extends FilterOutputStream {
        private final MessageDigest md;

        HashingOutputStream(OutputStream out) {
            super(out);
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void write(int b) throws IOException {
            md.update((byte) b);
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            md.update(b, off, len);
            out.write(b, off, len);
        }

        byte[] digest() throws IOException {
            out.flush();
            return md.digest();
        }
    }

    // ------------------------------------------------------------------ CLI

    private record Parsed(Options opts, Path archive) {
    }

    private static Parsed parseArgs(String[] args) {
        Path out = null;
        List<LiveMap> maps = new ArrayList<>();
        Integer from = null;
        Integer to = null;
        boolean dryRun = false;
        boolean allowIncomplete = false;
        boolean selfDedup = true;
        boolean verbose = false;
        boolean exactLive = false;
        CorruptPolicy onCorrupt = CorruptPolicy.FAIL;
        Path archive = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--dry-run" -> dryRun = true;
                case "--allow-incomplete" -> allowIncomplete = true;
                case "--no-self-dedup" -> selfDedup = false;
                case "--verbose" -> verbose = true;
                case "--exact-live" -> exactLive = true;
                case "--on-corrupt" -> {
                    if (++i >= args.length) {
                        throw new IllegalArgumentException("--on-corrupt needs fail or skip");
                    }
                    onCorrupt = switch (args[i].toLowerCase()) {
                        case "fail" -> CorruptPolicy.FAIL;
                        case "skip" -> CorruptPolicy.SKIP;
                        default -> throw new IllegalArgumentException(
                                "--on-corrupt wants fail or skip, got '" + args[i] + "'");
                    };
                }
                case "--out" -> {
                    if (++i >= args.length) {
                        throw new IllegalArgumentException("--out needs a directory");
                    }
                    out = Path.of(args[i]);
                }
                case "--live" -> {
                    if (++i >= args.length) {
                        throw new IllegalArgumentException("--live needs PREFIX=DIR");
                    }
                    int eq = args[i].indexOf('=');
                    if (eq <= 0 || eq == args[i].length() - 1) {
                        throw new IllegalArgumentException("--live wants PREFIX=DIR, got '" + args[i] + "'");
                    }
                    maps.add(new LiveMap(args[i].substring(0, eq), Path.of(args[i].substring(eq + 1))));
                }
                case "--from" -> {
                    if (++i >= args.length) {
                        throw new IllegalArgumentException("--from needs a version id");
                    }
                    from = Integer.parseInt(args[i]);
                }
                case "--to" -> {
                    if (++i >= args.length) {
                        throw new IllegalArgumentException("--to needs a version id");
                    }
                    to = Integer.parseInt(args[i]);
                }
                default -> {
                    if (a.startsWith("-")) {
                        throw new IllegalArgumentException("unknown option: " + a);
                    }
                    if (archive != null) {
                        throw new IllegalArgumentException("more than one archive: " + archive + " and " + a);
                    }
                    archive = Path.of(a);
                }
            }
        }
        if (out == null) {
            throw new IllegalArgumentException("--out DIR is required");
        }
        if (archive == null) {
            throw new IllegalArgumentException("missing <archive.hbk>");
        }
        if (from != null && to != null && from > to) {
            throw new IllegalArgumentException("--from " + from + " is after --to " + to);
        }
        return new Parsed(new Options(out, maps, from, to, dryRun, allowIncomplete, selfDedup, verbose,
                exactLive, onCorrupt), archive);
    }
}