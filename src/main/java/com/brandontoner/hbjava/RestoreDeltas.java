package com.brandontoner.hbjava;

import java.io.ByteArrayOutputStream;
import java.io.BufferedOutputStream;
import java.io.FilterOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Delta restore: extract, per backup version, only the files that changed since the previous
 * version and that are not already present in a mapped live directory.
 *
 * <p>For every version {@code V} (chronological) and every share, {@code V}'s file list is
 * compared against {@code V-1}'s: a file is a <em>candidate</em> when it is new, or when its
 * size or mtime differs. (Hyper Backup rewrites chunk-list offsets and ctimes for untouched
 * files whenever it regenerates the metadata index, so those fields are deliberately NOT part
 * of the change test - on a real archive they flag ~40% of the tree every version.) Each
 * candidate is then checked against the live copy - stat'd lazily the first time a candidate
 * needs it, then memoized (no up-front walk of the live tree): when the live file's
 * size AND mtime match the backup's, it is skipped without reading any bytes (rsync quick-check
 * semantics); otherwise - or with {@code --exact-live} - a parallel byte scan stops at the first
 * mismatch. A size mismatch alone is conclusive, so those files are extracted without a scan.
 * With self-dedup on (the default), a candidate whose content was already extracted earlier
 * in this run is skipped too, so every distinct file lands in exactly one timestamp folder.
 * The dedup memory is per-run: files a previous run already extracted are trusted on size
 * alone and never re-read, so a re-run costs stats, not a full re-hash of the output tree
 * (the trade-off: content identical to an earlier run's output may be written again - a
 * duplicate copy, never a wrong or missing file).
 *
 * <p>Resume: a completed version folder is recorded in {@code <out>/.hbjava-state/v<id>.done}
 * (folder name + options fingerprint + counts). A later run skips any version whose marker
 * matches the current fingerprint and whose folder is still on disk, so a restore interrupted
 * at version 400 of 500 re-walks 101 versions, not 500; a skipped version's database is still
 * read when the next version's change diff needs it as its baseline. {@code --force} ignores
 * the markers and dry-run neither reads nor writes them. Markers are written after each
 * version's last file commits; a missing, stale, or unreadable marker just re-walks that
 * version (whose already-extracted files are still trusted on size), so the safe direction to
 * fail in is always "re-walk".
 *
 * <p>Output layout: {@code <out>/<timestamp>/<share>/<path>}, where {@code <timestamp>} is the
 * version time as {@code yyyy-MM-dd_HH-mm-ss} in the local zone ({@code version-<id>} when the
 * archive records no timestamp). Files deleted in a version are not represented in the output -
 * this extracts content, it does not mirror deletions. Unchanged files appear only in the
 * version where they last changed; the first processed version is the baseline and contains
 * everything that is not already live.
 *
 * <p>Name safety: the source NAS is Linux and stores names Windows cannot ({@code |}, {@code ?},
 * control characters), so every path segment is percent-escaped deterministically (see
 * {@link #sanitizeSegment}) - clean names pass through byte-identical. Entries that still collide
 * on a case-insensitive file system (names differing only in case) get a {@code ~<hash>} suffix
 * and a warning, never a silent overwrite.
 *
 * <pre>
 * usage: restore-deltas --out DIR &lt;archive.hbk&gt; [options]
 *   --out DIR              required; output root
 *   --live PREFIX=DIR      repeatable; archive paths under PREFIX (e.g. {@code homes/brandon})
 *                          are compared against DIR (stat'd lazily, then memoized); files outside
 *                          every prefix are never live-deduped
 *   --from N, --to N       inclusive version-id range (default: every version)
 *   --dry-run              count what would be extracted, write nothing
 *   --allow-incomplete     also process versions whose status is not "Complete"
 *   --no-self-dedup        re-extract content already extracted at an earlier version
 *   --exact-live           never trust size+mtime alone; byte-scan every same-size candidate
 *   --verbose              one line per file
 *   --on-corrupt fail|skip what to do when the archive's checksums disagree with the data:
 *                          fail (default) aborts the run with a stack trace; skip logs the
 *                          file and continues (counted as corrupt-skipped)
 *   --stat-threads N       live-stat prefetch pool size (default: auto, capped at 32);
 *                          stats are pure network I/O wait, so oversubscribing is usually
 *                          safe when the live tree is a remote drive
 *   --force                ignore .hbjava-state resume markers; re-walk every version
 *                          (markers are still rewritten; already-extracted files are still
 *                          trusted on size, so delete the output for a true re-extraction)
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

    /** Live-copy state for one archive path: size + mtime (seconds), from a stat of the live copy. */
    public record LiveState(long size, long mtimeSec) { }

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
            CorruptPolicy onCorrupt,
            Path logFile,
            int statThreads,
            boolean force) {

        public Options {
            liveMaps = liveMaps == null ? List.of() : List.copyOf(liveMaps);
            onCorrupt = onCorrupt == null ? CorruptPolicy.FAIL : onCorrupt;
        }

        /** Options without a log file (library use: no stdout/stderr tee). */
        public Options(Path out, List<LiveMap> liveMaps, Integer fromVersion, Integer toVersion,
                       boolean dryRun, boolean allowIncomplete, boolean selfDedup, boolean verbose,
                       boolean exactLive, CorruptPolicy onCorrupt) {
            this(out, liveMaps, fromVersion, toVersion, dryRun, allowIncomplete, selfDedup, verbose,
                    exactLive, onCorrupt, null, 0, false);
        }

        /** Options without an explicit corrupt policy (defaults to {@link CorruptPolicy#FAIL}). */
        public Options(Path out, List<LiveMap> liveMaps, Integer fromVersion, Integer toVersion,
                       boolean dryRun, boolean allowIncomplete, boolean selfDedup, boolean verbose,
                       boolean exactLive) {
            this(out, liveMaps, fromVersion, toVersion, dryRun, allowIncomplete, selfDedup, verbose,
                    exactLive, CorruptPolicy.FAIL, null, 0, false);
        }

        /** Options without an exact-live flag (trusts size+mtime for the live check). */
        public Options(Path out, List<LiveMap> liveMaps, Integer fromVersion, Integer toVersion,
                       boolean dryRun, boolean allowIncomplete, boolean selfDedup, boolean verbose) {
            this(out, liveMaps, fromVersion, toVersion, dryRun, allowIncomplete, selfDedup, verbose,
                    false, CorruptPolicy.FAIL, null, 0, false);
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
            int skippedExisting,
            int renamedCollision,
            int skippedTooLong,
            int skippedUnsupported,
            int skippedCorrupt,
            long bytes) {
    }

    /** The whole run: one stat per processed version, in processing order, the number of chunks
     *  recovered despite a bad bucket-index CRC32 (MD5-verified; see {@link HyperBackup}) - a
     *  non-zero count means the archive has damaged index records, not that extraction failed -
     *  and the number of versions skipped because a resume marker said they were already done. */
    public record Result(List<VersionStat> versions, long recoveredChunks, int resumedVersions) {
        public Result(List<VersionStat> versions) {
            this(versions, 0, 0);
        }

        public Result(List<VersionStat> versions, long recoveredChunks) {
            this(versions, recoveredChunks, 0);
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

        public int totalSkippedExisting() {
            return versions.stream().mapToInt(VersionStat::skippedExisting).sum();
        }

        public int totalRenamedCollisions() {
            return versions.stream().mapToInt(VersionStat::renamedCollision).sum();
        }

        public int totalSkippedTooLong() {
            return versions.stream().mapToInt(VersionStat::skippedTooLong).sum();
        }

        public int totalSkippedCorrupt() {
            return versions.stream().mapToInt(VersionStat::skippedCorrupt).sum();
        }

        public int totalSkippedUnsupported() {
            return versions.stream().mapToInt(VersionStat::skippedUnsupported).sum();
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
        PrintStream savedOut = System.out;
        PrintStream savedErr = System.err;
        OutputStream logStream = null;
        int exitCode = 0;
        try {
            // Tee stdout/stderr into <out>/hbjava.log (append): the console keeps its normal
            // streams, the log file gets everything in write order - progress, warnings, error
            // messages and stack traces - so a failed or restarted run is diagnosable after the
            // fact, not just while someone is watching the terminal. Each line carries a
            // [HH:mm:ss.SSS] stamp, so a stalled run shows up as a gap between lines.
            if (opts.logFile() != null) {
                Files.createDirectories(opts.out());
                logStream = new BufferedOutputStream(
                        new FileOutputStream(opts.logFile().toFile(), true), 1 << 16);
                System.setOut(new PrintStream(
                        new TimestampedOutputStream(new TeeOutputStream(savedOut, logStream)), true));
                System.setErr(new PrintStream(
                        new TimestampedOutputStream(new TeeOutputStream(savedErr, logStream)), true));
                System.out.printf("=== hbjava run %s | logging to %s | args: %s ===%n",
                        Instant.now(), opts.logFile(), String.join(" ", args));
            }
            Result r = run(archive, opts);
            // Per-version summaries are printed as each version finishes (see processVersion),
            // so only the run total is repeated here.
            System.out.printf("total: %d version(s), %d resumed, %d extracted, %d live-skipped, %d selfdup-skipped, "
                            + "%d already-existed, %d collision-renamed, %d too-long-skipped, "
                            + "%d corrupt-skipped, %d unsupported-skipped, %s%n",
                    r.versions().size(), r.resumedVersions(), r.totalExtracted(), r.totalSkippedLive(),
                    r.totalSkippedSelfDup(), r.totalSkippedExisting(), r.totalRenamedCollisions(),
                    r.totalSkippedTooLong(),
                    r.totalSkippedCorrupt(),
                    r.totalSkippedUnsupported(),
                    humanBytes(r.totalBytes()));
            if (r.totalRenamedCollisions() > 0) {
                System.out.println("note: collision-renamed files would have overwritten a different"
                        + " file on a case-insensitive file system (names differing only in case,"
                        + " or reserved-name/%XX edges); each was restored under a '~<hash>' name"
                        + " instead - see the warnings above for the source pair");
            }
            if (r.totalSkippedTooLong() > 0) {
                System.out.println("note: too-long-skipped files exceed this machine's path-length"
                        + " limit (see the 'path limits' line above; NTFS's 255-per-component cap"
                        + " holds even with long-path support) and cannot be restored here as-is;"
                        + " every warning above names the file");
            }
            if (r.totalSkippedUnsupported() > 0) {
                System.out.println("note: unsupported-skipped files are whole-file dedup entries"
                        + " (negative off_virtual_file, Pool/file_pool) - hbjava cannot decode that"
                        + " blob format yet; every warning above names the file that was skipped");
            }
            if (r.recoveredChunks() > 0) {
                System.out.printf("note: recovered %d chunk(s) despite bad bucket-index CRC32 "
                                + "(MD5-verified; the archive has damaged index records, but the "
                                + "extracted data is correct)%n",
                        r.recoveredChunks());
            }
        } catch (HbkException e) {
            System.err.println("error: " + e.getMessage());
            e.printStackTrace();
            exitCode = 1;
        } catch (Exception e) {
            System.err.println("error: " + e);
            e.printStackTrace();
            exitCode = 1;
        } finally {
            if (logStream != null) {
                System.out.flush();
                System.err.flush();
                System.setOut(savedOut);
                System.setErr(savedErr);
                try {
                    logStream.close();
                } catch (IOException ignored) {
                    // best effort
                }
            }
            if (exitCode != 0) {
                System.exit(exitCode);
            }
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
        LiveCache live = new LiveCache(opts.liveMaps());
        if (!opts.liveMaps().isEmpty()) {
            progress(String.format(
                    "live checks: on - each share's changed files' live paths stat'd in parallel,"
                            + " memoized per run (%d mapping(s))",
                    opts.liveMaps().size()));
        }
        // Windows path-length policy for THIS machine, probed once per run: MAX_PATH (259 usable
        // chars) unless long-path support is on in both the OS policy and this JVM's manifest -
        // only a real deep write answers that. Targets over the limit (or over NTFS's absolute
        // 255-per-component cap) cannot be restored here: they are skipped with a warning.
        int maxPathLen = probePathLimit(opts.out().resolve(".staging"));
        progress(String.format("path limits: %d chars total, 255 per name component%s",
                maxPathLen, maxPathLen > 260 ? " (long paths supported)" : ""));
        // Resume: markers from previous runs say which version folders are complete under which
        // options. A marker only authorizes a skip when its fingerprint matches AND the folder it
        // names is still on disk. --force ignores markers; dry-run neither reads nor writes them
        // (its output must stay a pure function of the archive and the options, not of mutable
        // state on disk).
        String resumeFingerprint = resumeFingerprint(archive, opts);
        Map<Long, ResumeMarker> resumeMarkers = loadResumeMarkers(opts.out());
        boolean resumeActive = !opts.force() && !opts.dryRun();
        if (opts.force() && !resumeMarkers.isEmpty()) {
            progress(String.format("resume: --force - ignoring %d completed version marker(s)",
                    resumeMarkers.size()));
        } else if (resumeActive && !resumeMarkers.isEmpty()) {
            progress(String.format("resume: %d completed version marker(s) in %s - done versions will be skipped",
                    resumeMarkers.size(), opts.out().resolve(STATE_DIR)));
        }
        List<VersionStat> stats = new ArrayList<>();
        // Concurrent: async file tasks add to this set off the fork-join pool. A plain HashSet
        // would corrupt or lose entries under concurrent add; newKeySet().add is atomic, so
        // exactly one of two identical-content files wins the write (the safe direction).
        Set<String> extractedHashes = ConcurrentHashMap.newKeySet();
        // Target path (lowercased) -> owning archive path, for the collision backstop: two
        // archive entries that sanitize to the same Windows path (case-only differences, the
        // reserved-name and %XX edges) must never silently overwrite each other. Per-run memory,
        // ~1.5M entries on a full archive - cheap next to the dedup hash set.
        Map<String, String> targetOwners = new ConcurrentHashMap<>();
        // Serializes every hb.extract across the file tasks: HyperBackup holds ONE shared
        // ChunkReader (a seek+read RandomAccessFile, plain HashMaps, an LRU bucket cache) that
        // is not thread-safe, so concurrent decodes would corrupt reads. The stats and
        // skip/extract decisions run in parallel off the common pool; decodes funnel through
        // this lock. (Making ChunkReader itself thread-safe would remove this - option B.)
        Object extractLock = new Object();
        long recovered = 0;
        int resumedVersions = 0;
        // One pool for the latency-bound live-stat prefetch, created right before the work it
        // serves so the finally below always reaps it. Right now that is the only kind of
        // parallel work; if extraction is ever parallelized too (a different device: E: vs the
        // live share), give it its own pool rather than sharing this one.
        ExecutorService liveStatPool = opts.liveMaps().isEmpty() ? null : newLiveStatPool(opts.statThreads());
        try (HyperBackup hb = HyperBackup.open(archive)) {
            List<BackupVersion> vs = new ArrayList<>(hb.versions());
            vs.sort((a, b) -> {
                long ta = a.timestamp() == null ? Long.MIN_VALUE : a.timestamp();
                long tb = b.timestamp() == null ? Long.MIN_VALUE : b.timestamp();
                int c = Long.compare(ta, tb);
                return c != 0 ? c : Integer.compare(a.id(), b.id());
            });
            progress(String.format(
                    "restore: %d version(s) from %s -> %s | %d live mapping(s), self-dedup %s, "
                            + "on-corrupt %s%s",
                    vs.size(), archive, opts.out(), opts.liveMaps().size(),
                    opts.selfDedup() ? "on (within this run)" : "off", opts.onCorrupt(),
                    opts.dryRun() ? ", DRY RUN" : ""));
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
            // Plan pass: apply the same range/status filters and folder naming the execute pass
            // uses, and decide resume skips up front. Skipped versions still claim their folder
            // (uniqueFolder), so later versions get the SAME names they got in the run that wrote
            // the markers - folder naming must not depend on what ends up being skipped.
            List<VersionPlan> plans = new ArrayList<>();
            for (BackupVersion v : vs) {
                if (opts.fromVersion() != null && v.id() < opts.fromVersion()) {
                    if (v.id() != seedId) {
                        continue;
                    }
                    plans.add(new VersionPlan(v, null, true, false, false));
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
                boolean resumable = resumeActive
                        && isResumable(resumeMarkers.get((long) v.id()), folder, resumeFingerprint, opts.out());
                plans.add(new VersionPlan(v, folder, false, resumable, false));
            }
            // Which skipped versions need their database read as a diff baseline? A skipped
            // version's map is consumed by the next PROCESSED version (changedEntries diffs
            // against it), so read it iff some later plan processes. Deliberately conservative -
            // it may over-read when a seed or another skip intervenes: a wasted DB read is
            // harmless, a missing baseline would diff the next version against a stale map.
            boolean processAhead = false;
            for (int i = plans.size() - 1; i >= 0; i--) {
                VersionPlan p = plans.get(i);
                if (p.resumable()) {
                    plans.set(i, new VersionPlan(p.v(), p.folder(), p.seed(), true, processAhead));
                } else if (!p.seed()) {
                    processAhead = true;
                }
            }
            boolean anyProcess = plans.stream().anyMatch(p -> !p.seed() && !p.resumable());
            for (VersionPlan p : plans) {
                if (p.seed()) {
                    if (!anyProcess) {
                        continue; // nothing will consume the baseline: skip the seed's DB read too
                    }
                    // seed pass: build the maps, extract nothing
                    for (String share : shares) {
                        if (hb.shareVersions(share).contains(p.v().id())) {
                            prevByShare.put(share, fileMap(hb.entries(share, p.v().id())));
                        }
                    }
                    continue;
                }
                if (p.resumable()) {
                    resumedVersions++;
                    progress(String.format("resume: version %d (%s) already restored - skipping",
                            p.v().id(), p.folder()));
                    if (p.needsBaseline()) {
                        for (String share : shares) {
                            if (hb.shareVersions(share).contains(p.v().id())) {
                                prevByShare.put(share, fileMap(hb.entries(share, p.v().id())));
                            }
                        }
                    }
                    continue;
                }
                VersionStat stat = processVersion(hb, p.v(), p.folder(), opts, extractedHashes,
                        prevByShare, shares, live, targetOwners, maxPathLen, liveStatPool,
                        extractLock).join();
                stats.add(stat);
                writeResumeMarker(opts, resumeFingerprint, p.v(), p.folder(), stat);
            }
            recovered = hb.recoveredChunks();
        } finally {
            shutdownExecutor(liveStatPool);
        }
        // best effort: remove the staging dir if every file was committed (or nothing was run)
        try {
            Files.deleteIfExists(opts.out().resolve(".staging"));
        } catch (IOException ignored) {
            // non-empty staging dir means the run was interrupted; leave it for inspection
        }
        if (!opts.liveMaps().isEmpty()) {
            progress(String.format("live checks: %d distinct live path(s) stat'd, rest cache hits",
                    live.statCount()));
        }
        return new Result(stats, recovered, resumedVersions);
    }

    /** Bound the live-stat prefetch to this many paths in flight - a single share can be 1.5M
     *  entries, and holding every future/path at once would spike memory by hundreds of MB. */
    private static final int LIVE_PREFETCH_WINDOW = 8192;

    private static CompletableFuture<VersionStat> processVersion(HyperBackup hb, BackupVersion v, String folder,
                                              Options opts, Set<String> extractedHashes,
                                              Map<String, Map<String, ArchiveEntry>> prevByShare,
                                              List<String> shares,
                                              LiveCache live,
                                              Map<String, String> targetOwners,
                                              int maxPathLen,
                                              ExecutorService liveStatPool,
                                              Object extractLock) throws IOException {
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
            List<ArchiveEntry> candidates = changedEntries(cur, prev);
            int shareCands = candidates.size();
            // Warm the live-stat cache in bounded windows and overlap it with processing: each stat
            // is an independent, latency-bound round-trip to the live tree (an SMB share in
            // practice), and stat'ing them one file at a time inside processFile dominated a fresh
            // run. Windows keep the in-flight futures/paths bounded (a single share can be 1.5M
            // entries) while each window's stats run in parallel on the pool. The prefetch for the
            // NEXT window is kicked off before the current window is processed, so stat'ing
            // overlaps with the previous window's (often much slower) extract/scan instead of the
            // two phases strictly alternating. Stats are memoized, so the process loop reads them
            // from cache. No-op when there is no pool (no live maps); a stat that fails is simply
            // not cached and processFile's lazy call retries it, so a prefetch hiccup can never
            // change a result.
            CompletableFuture<Void> windowStats = live.prefetch(
                    candidatePaths(candidates.subList(0, Math.min(LIVE_PREFETCH_WINDOW, shareCands))),
                    liveStatPool);
            for (int start = 0; start < shareCands; start += LIVE_PREFETCH_WINDOW) {
                List<ArchiveEntry> window = candidates.subList(
                        start, Math.min(start + LIVE_PREFETCH_WINDOW, shareCands));
                // Kick off the NEXT window's prefetch now so it overlaps with processing this one;
                // windowStats still refers to THIS window. At most two windows are in flight.
                int nextStart = start + LIVE_PREFETCH_WINDOW;
                CompletableFuture<Void> nextWindowStats = nextStart < shareCands
                        ? live.prefetch(candidatePaths(candidates.subList(nextStart,
                                Math.min(nextStart + LIVE_PREFETCH_WINDOW, shareCands))), liveStatPool)
                        : CompletableFuture.completedFuture(null);
                // Block on THIS window's stats before processing it so processFile reads memoized
                // values instead of racing the prefetch (a lazy state() call would stat the same
                // path a second time). The next window's stats have been running since the previous
                // iteration, so this join usually returns immediately.
                windowStats.join();
                // Each candidate becomes a task on the fork-join common pool: the stats and
                // skip/extract decisions (the Files.isRegularFile hotspot the profiler flagged)
                // run in parallel, while hb.extract funnels through extractLock so the shared
                // ChunkReader is only ever decoded by one thread. allOf bounds this window, and
                // the next window's prefetch (kicked off above) overlaps with it. A fatal error
                // in any task fails this window's join (and thus the version); under SKIP,
                // processFile absorbs corruption internally so this never trips.
                List<CompletableFuture<Void>> fileFutures = new ArrayList<>(window.size());
                for (ArchiveEntry curE : window) {
                    agg.candidates.incrementAndGet();
                    fileFutures.add(CompletableFuture.runAsync(() -> {
                        try {
                            processFile(hb, curE, tsDir, opts, extractedHashes, agg, v.id(),
                                    live, targetOwners, maxPathLen, extractLock);
                        } catch (IOException ex) {
                            throw new CompletionException(ex);
                        }
                    }));
                    if (agg.candidates.get() % 2000 == 0) {
                        progress(String.format("  ... %d candidates processed (%.0fs elapsed)",
                                agg.candidates.get(), (System.nanoTime() - versionStart) / 1e9));
                    }
                }
                try {
                    CompletableFuture.allOf(fileFutures.toArray(new CompletableFuture[0])).join();
                } catch (CompletionException ce) {
                    Throwable cause = ce;
                    while (cause instanceof CompletionException
                            && ((CompletionException) cause).getCause() != null) {
                        cause = cause.getCause();
                    }
                    if (cause instanceof IOException ioe) {
                        throw ioe; // keep the throws-IOException contract run() expects
                    }
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    if (cause instanceof Error err) {
                        throw err;
                    }
                    throw ce;
                }
                windowStats = nextWindowStats;
            }
            prevByShare.put(share, cur);
            progress(String.format("[%s] %s: %d entries listed in %.1fs, %d candidates",
                    folder, share, entries.size(), (System.nanoTime() - tList) / 1e9, shareCands));
        }
        VersionStat stat = new VersionStat(v.id(), v.timestamp(), folder, agg.candidates.get(),
                agg.extracted.get(), agg.skippedLive.get(), agg.skippedSelfDup.get(),
                agg.skippedExisting.get(), agg.renamedCollision.get(), agg.skippedTooLong.get(),
                agg.skippedUnsupported.get(), agg.skippedCorrupt.get(), agg.bytes.get());
        progress(formatVersionStat(stat, (System.nanoTime() - versionStart) / 1e9));
        // The body ran to completion synchronously - any IOException from processFile already
        // threw above - so this future is already complete; run() joins it for the result.
        return CompletableFuture.completedFuture(stat);
    }

    /**
     * Entries of {@code cur} that changed since {@code prev} - new, or differing in size or
     * mtime - in {@code cur}'s iteration order, so the serial process loop sees candidates in the
     * same order an inline diff would. {@code prev == null} (the first processed version) makes
     * every file a candidate.
     *
     * <p>Change test = size + mtime only. Hyper Backup rewrites off_virtual_file (and ctime) for
     * untouched files when it regenerates the metadata index - on a real archive that flagged
     * ~449k of 766k files between two consecutive versions - so those fields must not drive the
     * delta.
     */
    private static List<ArchiveEntry> changedEntries(Map<String, ArchiveEntry> cur,
                                                     Map<String, ArchiveEntry> prev) {
        List<ArchiveEntry> out = new ArrayList<>();
        for (Map.Entry<String, ArchiveEntry> e : cur.entrySet()) {
            ArchiveEntry old = prev == null ? null : prev.get(e.getKey());
            ArchiveEntry curE = e.getValue();
            if (old != null && old.size() == curE.size() && old.mtimeSec() == curE.mtimeSec()) {
                continue; // untouched since the previous version
            }
            out.add(curE);
        }
        return out;
    }

    /** The LiveCache key ({@code share/path}, exactly as processFile builds it) for each entry. */
    private static List<String> candidatePaths(List<ArchiveEntry> candidates) {
        List<String> out = new ArrayList<>(candidates.size());
        for (ArchiveEntry e : candidates) {
            out.add(e.share() + "/" + e.path());
        }
        return out;
    }

    /** Progress lines go to stdout and flush immediately (long runs are watched via logs). */
    private static void progress(String line) {
        System.out.println(line);
        System.out.flush();
    }

    /**
     * One line per finished version: how many candidates it had and what became of each. Printed
     * as soon as a version completes, so a long - or restarted - run is never silent about why it
     * is (or is not) writing files.
     */
    static String formatVersionStat(VersionStat s, double elapsedSec) {
        return String.format(
                "v%-4d %s: %d candidate(s) -> %d extracted, %d live-skip, %d selfdup-skip, "
                        + "%d already-exist%s%s%s%s%s (%.0fs)",
                s.versionId(), s.folder(), s.candidates(), s.extracted(), s.skippedLive(),
                s.skippedSelfDup(), s.skippedExisting(),
                s.renamedCollision() > 0 ? ", COLLISION-RENAMED=" + s.renamedCollision() : "",
                s.skippedTooLong() > 0 ? ", TOO-LONG=" + s.skippedTooLong() : "",
                s.skippedUnsupported() > 0 ? ", UNSUPPORTED=" + s.skippedUnsupported() : "",
                s.skippedCorrupt() > 0 ? ", CORRUPT-SKIP=" + s.skippedCorrupt() : "",
                s.bytes() > 0 ? ", " + humanBytes(s.bytes()) : "",
                elapsedSec);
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

    /**
     * A small fixed pool for the latency-bound live-stat prefetch. SMB stats are pure I/O wait,
     * so a couple of threads per core hide the network round-trips without oversubscribing the
     * NAS or this machine (the cap matters on a resource-starved host - hundreds of threads would
     * not help and would cost stack memory). {@code statThreads > 0} (the {@code --stat-threads}
     * knob) overrides the auto sizing; anything else falls back to the formula. Daemon threads so
     * a bug can never keep the JVM alive; the run also shuts the pool down explicitly.
     */
    private static ExecutorService newLiveStatPool(int statThreads) {
        int threads = statThreads > 0
                ? statThreads
                : Math.min(32, Math.max(8, Runtime.getRuntime().availableProcessors() * 2));
        return Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "hbjava-live-stat");
            t.setDaemon(true);
            return t;
        });
    }

    /** Shut a prefetch pool down without throwing: wait briefly for stragglers, then force. */
    private static void shutdownExecutor(ExecutorService pool) {
        if (pool == null) {
            return;
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException ie) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static void processFile(HyperBackup hb, ArchiveEntry e, Path tsDir, Options opts,
                                    Set<String> extractedHashes, VersionAgg agg, int versionId,
                                    LiveCache live, Map<String, String> targetOwners,
                                    int maxPathLen, Object extractLock)
            throws IOException {
        Long ovf = e.virtualFileOffset();
        if (ovf == null || ovf < 0) {
            // Whole-file dedup entry: a negative off_virtual_file means the file's content lives
            // whole in Pool/file_pool instead of as chunks. The reference implementation documents
            // -1 as the sentinel, but real archives use other negatives (brandon-nas_1.hbk's
            // config.dss has -59), so guard on < 0, not == -1. hbjava cannot decode the file_pool
            // blob yet (its payload is neither plain XZ, LZ4, nor raw - see RESUME.md), so count
            // and warn instead of aborting: one undecodable app-config file must not stop a
            // multi-million-file restore. The per-version and total summaries report the count.
            agg.skippedUnsupported.incrementAndGet();
            System.err.printf("warning: %s/%s: whole-file dedup entry (off_virtual_file=%d,"
                            + " Pool/file_pool) - unsupported, skipping%n",
                    e.share(), e.path(), ovf);
            return;
        }
        String archivePath = e.share() + "/" + e.path();
        // Windows-illegal characters (the NAS is Linux and happily stores '|', '?', ':' etc. -
        // the real archive has a file named "Clue Crew? ... (01|15|2020).mp4") are percent-
        // escaped here, deterministically; see sanitizeSegment for the exact rules.
        Path target = tsDir.resolve(sanitizeSegment(e.share())).resolve(sanitizePath(e.path()));
        // Path-length gate, before anything expensive: NTFS caps every name component at 255
        // chars regardless of long-path support, and the full path at the machine's probed limit
        // (259 usable MAX_PATH chars unless long paths are on). Such files cannot be restored to
        // this drive at all - warn, count, carry on, rather than abort a multi-hour restore over
        // one deep path (a real example: a .gradle/caches transforms file whose full target path
        // is ~310 chars).
        String tooLong = pathLimitProblem(target, maxPathLen);
        if (tooLong != null) {
            agg.skippedTooLong.incrementAndGet();
            System.err.printf("warning: %s/%s: target path %s - skipping (Windows path-length"
                    + " limit)%n", e.share(), e.path(), tooLong);
            return;
        }
        // Collision backstop: sanitization is injective per character, but the file system is
        // not - two archive entries differing only in case (or hitting a reserved-name edge)
        // still land on one Windows path. First claim keeps it; later ones get a deterministic
        // '~<hash>' suffix and a warning, never a silent overwrite.
        target = resolveTargetCollision(target, archivePath, targetOwners, agg);
        targetOwners.putIfAbsent(targetKey(target), archivePath);
        // Already extracted by an earlier run? Checked BEFORE the live copy on purpose: this is a
        // cheap local stat, and on a restarted run it avoids a slow SMB stat (and possibly a byte
        // scan) for files that are already done. Restarts are idempotent: an existing file with
        // the same size IS this version's output, so skip it (and say so) instead of silently
        // decoding and re-writing it. A size mismatch means the existing file is stale, so fall
        // through.
        //
        // Trust the existing file on size alone (the same policy live copies get) and do NOT
        // re-read it to rebuild the self-dedup hash set: that rescan read every byte already
        // extracted on each re-run and dominated re-run time. The hash set is per-run memory;
        // the only thing a restart loses is cross-run dedup - content identical to something an
        // earlier run already extracted may be written again under this version's folder. That
        // is a duplicate copy, never a wrong or missing file (the set can only shrink, so it can
        // only cause more writes, never a false skip), so it is the safe direction to fail in.
        // (If duplicates ever matter, the fix is a persisted hash manifest, not a rescan.)
        if (Files.isRegularFile(target)) {
            try {
                if (Files.size(target) == e.size()) {
                    agg.skippedExisting.incrementAndGet();
                    if (opts.verbose()) {
                        System.out.println("skip (already extracted): " + archivePath);
                    }
                    return;
                }
            } catch (IOException gone) {
                // vanished between the check and the stat: fall through and extract
            }
        }
        // Live copy? Stat'd lazily (and memoized) by LiveCache - no up-front walk of the live tree.
        LiveState ls = live.state(archivePath);
        if (ls != null) {
            boolean sizeMatch = ls.size() == e.size();
            if (sizeMatch && !opts.exactLive() && ls.mtimeSec() == e.mtimeSec()) {
                // Same size AND same mtime: the live copy is this file (rsync quick-check
                // semantics). Skip without reading a byte - the common case for untouched files.
                agg.skippedLive.incrementAndGet();
                if (opts.verbose()) {
                    System.out.println("skip (live-identical, size+mtime): " + archivePath);
                }
                return;
            }
            if (sizeMatch) {
                // Same size but mtime differs (or --exact-live): settle it with a byte scan.
                Path liveFile = livePathFor(opts.liveMaps(), archivePath);
                if (liveFile != null && identicalToLive(hb, e, liveFile, extractLock)) {
                    agg.skippedLive.incrementAndGet();
                    if (opts.verbose()) {
                        System.out.println("skip (live-identical, byte-scan): " + archivePath);
                    }
                    return;
                }
            }
            // size differs (conclusive) or the scan found a mismatch: fall through and extract.
        }
        if (opts.dryRun()) {
            agg.extracted.incrementAndGet(); // in dry-run, "extracted" counts what would be written
            agg.bytes.addAndGet(e.size());
            if (opts.verbose()) {
                System.out.printf("would extract: %s (%s)%n", archivePath, humanBytes(e.size()));
            }
            return;
        }
        // Extract to a staging file first: the timestamp folder is only created once a file is
        // actually committed, so versions whose every candidate got deduped leave no empty dirs.
        Path staging = opts.out().resolve(".staging");
        Files.createDirectories(staging);
        // Staging names carry no meaning - scratch space, never user-visible, gone the moment a
        // file commits - so a bare UUID keeps them 41 chars (within every limit, always) and
        // unique. The old flattened-path name blew past NTFS's 255-per-component cap on deep
        // archive paths (a real .gradle/caches transforms path flattened to 267 chars).
        Path staged = staging.resolve(UUID.randomUUID() + ".part");
        byte[] hash;
        try (OutputStream raw = Files.newOutputStream(staged);
             HashingOutputStream hos = new HashingOutputStream(raw)) {
            synchronized (extractLock) {
                hb.extract(e, hos);
            }
            hash = hos.digest();
        } catch (CorruptDataException cd) {
            // The archive's own checksums disagree with the data (damaged pool/index, or a
            // bad sector on the source disk). FAIL aborts with version+file context and the
            // original stack trace; SKIP logs the file and carries on.
            Files.deleteIfExists(staged);
            if (opts.onCorrupt() == CorruptPolicy.SKIP) {
                agg.skippedCorrupt.incrementAndGet();
                progress("CORRUPT (skipped): version " + versionId + " " + archivePath
                        + " [" + cd.getMessage() + "]");
                return;
            }
            throw new CorruptDataException(
                    "version " + versionId + ", file " + archivePath + ": " + cd.getMessage(), cd);
        } catch (IOException other) {
            // Any other failure while writing this file (shard/pool read, staging write, ...):
            // low-level exceptions name the record but not the file - add the version+file
            // context here so the error is diagnosable from the log alone. Only checksum damage
            // is skippable (--on-corrupt); an I/O failure is environmental and stays fatal.
            Files.deleteIfExists(staged);
            throw new HbkException(
                    "version " + versionId + ", file " + archivePath + ": " + other, other);
        }
        if (opts.selfDedup() && !extractedHashes.add(HexFormat.of().formatHex(hash))) {
            Files.deleteIfExists(staged);
            agg.skippedSelfDup.incrementAndGet();
            if (opts.verbose()) {
                System.out.println("skip (content already extracted): " + archivePath);
            }
            return;
        }
        Files.createDirectories(target.getParent());
        Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        agg.extracted.incrementAndGet();
        agg.bytes.addAndGet(e.size());
        if (opts.verbose()) {
            System.out.printf("extracted: %s (%s)%n", archivePath, humanBytes(e.size()));
        }
    }

    /**
     * True when the backup file and the live file are byte-identical: sizes must match (checked
     * here), then both streams are compared in parallel, stopping at the first mismatch. A live
     * file that cannot be read, or that vanished, counts as "not identical".
     */
    private static boolean identicalToLive(HyperBackup hb, ArchiveEntry e, Path live,
                                           Object extractLock) {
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
                synchronized (extractLock) {
                    hb.extract(e, cmp);
                }
            } catch (MismatchException mismatch) {
                return false;
            }
            return true; // extract() guarantees the backup side produced exactly e.size() bytes
        } catch (IOException readFailed) {
            return false;
        }
    }

    /**
     * Lazy replacement for an up-front live snapshot: instead of walking every mapped live
     * directory before the first file is extracted, each archive path's live counterpart is
     * stat'd the first time a candidate needs it, then memoized for the rest of the run - a path
     * repeated across versions costs one stat. Unmapped paths and vanished/unreadable entries are
     * memoized as absent (the old snapshot simply left them out), so both mean "no live copy".
     * The cache lives for one {@link #run}: a fresh run re-stats, so live changes made between
     * runs are picked up.
     */
    static final class LiveCache {
        /** Memoized "no live copy" - ConcurrentHashMap cannot hold null values. */
        private static final LiveState ABSENT = new LiveState(-1, -1);

        private final List<LiveMap> maps;
        private final ConcurrentHashMap<String, LiveState> cache = new ConcurrentHashMap<>();
        private final AtomicLong statCount = new AtomicLong();

        LiveCache(List<LiveMap> maps) {
            this.maps = maps;
        }

        /**
         * (size, mtime_sec) of the live counterpart, or {@code null} when the path is unmapped or
         * has no readable live copy - both mean "no live dedup possible, extract it".
         */
        LiveState state(String archivePath) {
            LiveState memo = cache.get(archivePath);
            if (memo != null) {
                return memo == ABSENT ? null : memo;
            }
            Path live = livePathFor(maps, archivePath);
            LiveState st;
            if (live == null) {
                st = ABSENT; // unmapped prefix: never live-deduped
            } else {
                try {
                    BasicFileAttributes a = Files.readAttributes(live, BasicFileAttributes.class);
                    st = new LiveState(a.size(),
                            a.lastModifiedTime().toInstant().getEpochSecond());
                } catch (IOException gone) {
                    st = ABSENT; // vanished or unreadable: same as the old snapshot's "left absent"
                }
                statCount.incrementAndGet();
            }
            cache.put(archivePath, st);
            return st == ABSENT ? null : st;
        }

        /** How many distinct live paths were actually stat'd (everything else was a cache hit). */
        long statCount() {
            return statCount.get();
        }

        /**
         * Stat the live counterparts of {@code archivePaths} concurrently, warming the cache so
         * the process loop reads memoized values instead of issuing one latency-bound SMB
         * round-trip per file. Each path is stat'd at most once; {@link #state} is exception-safe
         * (a failed stat is memoized absent and the lazy call retries it), so any completion
         * failure is swallowed rather than aborting the run over one bad path. Returns the batch's
         * completion future - infallible, so joining never throws - instead of blocking on it; the
         * caller joins when it needs the stats memoized, which is what lets a later step overlap
         * one window's prefetch with the previous window's processing. Without an executor (no live
         * maps) this is a no-op returning an already-completed future.
         */
        CompletableFuture<Void> prefetch(List<String> archivePaths, ExecutorService executor) {
            if (executor == null || archivePaths.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            CompletableFuture<?>[] futures = new CompletableFuture<?>[archivePaths.size()];
            for (int i = 0; i < archivePaths.size(); i++) {
                String archivePath = archivePaths.get(i);
                futures[i] = CompletableFuture.runAsync(() -> state(archivePath), executor);
            }
            // Hand back the batch future rather than blocking: completion is infallible (every stat
            // is exception-safe and a failed stat is simply left uncached for the lazy path to
            // retry), so the caller can join it wherever it actually needs the values.
            return CompletableFuture.allOf(futures).exceptionally(t -> null);
        }
    }

    private static Path livePathFor(List<LiveMap> maps, String archivePath) {
        // Sanitize for the same reason as output names: live dirs are Windows paths, and a raw
        // '|' or '?' would throw on resolve. Prefix matching runs against the sanitized path,
        // which is identical to the raw one for the clean prefixes used in practice.
        String safe = sanitizePath(archivePath);
        for (LiveMap m : maps) {
            Path p = m.livePath(safe);
            if (p != null) {
                return p;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ name safety

    /** Windows device names that cannot be file or directory names, in any case or extension. */
    private static final Set<String> RESERVED_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    /** True for characters Windows forbids in file names, plus C0/DEL control characters. */
    private static boolean needsEscape(char c) {
        return c < 0x20 || c == 0x7F || "<>:\"\\|?*".indexOf(c) >= 0;
    }

    /**
     * Make one path segment safe for a Windows file system, deterministically and (modulo the
     * documented edges) injectively, so two different archive names never silently collapse onto
     * one output name:
     *
     * <ul>
     *   <li>Characters Windows forbids ({@code < > : " \ | ? *}) and control characters become
     *       {@code %XX}. {@code %} itself is escaped only when the segment contains at least one
     *       such character - clean names (including names containing a literal {@code %}) pass
     *       through byte-identical, so output from earlier runs stays compatible and is not
     *       re-extracted under new names.</li>
     *   <li>Reserved device names (CON, PRN, AUX, NUL, COM1-9, LPT1-9, case-insensitive, any
     *       extension) get their first character escaped: {@code CON.mp4 -> %43ON.mp4}.</li>
     *   <li>Trailing dots/spaces are escaped: Win32 silently strips them, so {@code foo.} and
     *       {@code foo} would be the same file on disk while their string keys differ (which
     *       would defeat the collision map below).</li>
     * </ul>
     *
     * Known remaining edges (each caught loudly by the collision backstop
     * {@link #resolveTargetCollision}, never silently): a literal {@code foo%2E} name and a
     * trailing-dot {@code foo.} both sanitize to {@code foo%2E}; likewise a literal
     * {@code %43ON.mp4} and the reserved {@code CON.mp4}. Case-only differences ({@code Same.txt}
     * vs {@code same.txt}) are not a sanitization problem at all - no case-insensitive file
     * system can hold both - and the backstop renames the loser.
     */
    static String sanitizeSegment(String seg) {
        boolean dirty = false;
        for (int i = 0; i < seg.length() && !dirty; i++) {
            dirty = needsEscape(seg.charAt(i));
        }
        StringBuilder sb = new StringBuilder(seg.length() + 8);
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            if (needsEscape(c) || (c == '%' && dirty)) {
                sb.append('%').append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
            } else {
                sb.append(c);
            }
        }
        String out = sb.toString();
        if (isReservedName(out)) {
            char c = out.charAt(0);
            out = "%" + HEX[(c >> 4) & 0xF] + HEX[c & 0xF] + out.substring(1);
        }
        // Win32 strips trailing dots/spaces; escape that run so the on-disk name matches the key.
        int end = out.length();
        while (end > 0 && (out.charAt(end - 1) == '.' || out.charAt(end - 1) == ' ')) {
            end--;
        }
        if (end < out.length()) {
            StringBuilder tail = new StringBuilder();
            for (int i = end; i < out.length(); i++) {
                char c = out.charAt(i);
                tail.append('%').append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
            }
            out = out.substring(0, end) + tail;
        }
        return out;
    }

    /** Sanitize every segment of a '/'-separated archive path ({@code share/rel}). */
    static String sanitizePath(String path) {
        String[] parts = path.split("/", -1);
        StringBuilder sb = new StringBuilder(path.length() + 8);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(sanitizeSegment(parts[i]));
        }
        return sb.toString();
    }

    /** True when the segment's stem (before the first dot, trailing dots/spaces stripped) is a
     *  reserved device name - Windows reserves {@code CON} regardless of extension or case. */
    private static boolean isReservedName(String seg) {
        int dot = seg.indexOf('.');
        String stem = dot < 0 ? seg : seg.substring(0, dot);
        int end = stem.length();
        while (end > 0 && (stem.charAt(end - 1) == '.' || stem.charAt(end - 1) == ' ')) {
            end--;
        }
        stem = stem.substring(0, end);
        return !stem.isEmpty() && RESERVED_NAMES.contains(stem.toUpperCase(Locale.ROOT));
    }

    /** Lowercased target path string: the collision key. Windows file systems are
     *  case-insensitive; on case-sensitive ones this only over-detects (a suffix + warning),
     *  which is the safe direction. */
    private static String targetKey(Path target) {
        return target.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * First entry to claim a target path keeps it; a later entry that would land on the same
     * path gets a deterministic {@code ~<hash>} suffix (hash of its source archive path, so the
     * choice is stable across re-runs - iteration order is not) and a warning naming both
     * sources. Counted per version as collision-renamed.
     */
    private static Path resolveTargetCollision(Path target, String archivePath,
                                               Map<String, String> owners, VersionAgg agg) {
        // Atomic claim: putIfAbsent tests-and-sets in one step, so two concurrent files can
        // never both pass a get-check and then silently overwrite each other (the race this
        // replaces under async). null = this path now owns the clean name; a different non-null
        // owner means rename. The candidate loop claims with putIfAbsent too, so a suffix is
        // never handed to two files.
        String owner = owners.putIfAbsent(targetKey(target), archivePath);
        if (owner == null || owner.equals(archivePath)) {
            return target;
        }
        agg.renamedCollision.incrementAndGet();
        String name = target.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        String suffix = "~" + shortHash(archivePath);
        Path candidate = target.resolveSibling(base + suffix + ext);
        int n = 2;
        while (owners.putIfAbsent(targetKey(candidate), archivePath) != null) {
            candidate = target.resolveSibling(base + suffix + "-" + (n++) + ext);
        }
        System.err.printf("warning: path collision (case-insensitive file system): %s and %s"
                        + " - restoring the latter as %s%n",
                owner, archivePath, candidate);
        return candidate;
    }

    /** First 8 hex digits of the SHA-256 of a string - stable across runs, unlike map order. */
    private static String shortHash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)), 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Why this target path cannot be written on this file system, or {@code null} if it can.
     * {@code "component N > 255"} when a single name exceeds NTFS's absolute per-component cap
     * (long-path support does not lift it); {@code "total N > M"} when the full path exceeds the
     * machine's probed limit ({@code maxPathLen}). Pure string arithmetic - no file system access.
     */
    static String pathLimitProblem(Path target, int maxPathLen) {
        for (int i = 0; i < target.getNameCount(); i++) {
            int len = target.getName(i).toString().length();
            if (len > 255) {
                return "component " + len + " > 255";
            }
        }
        int total = target.toString().length();
        return total > maxPathLen ? "total " + total + " > " + maxPathLen : null;
    }

    /**
     * Probe this machine's effective per-path character limit, once per run. Windows caps paths
     * at MAX_PATH (260 including the terminator, so 259 usable) unless long-path support is on
     * in BOTH the OS policy (LongPathsEnabled) and the application's manifest (longPathAware) -
     * and java.exe's manifest is not ours to edit, so only a real deep write answers the question.
     * Returns 259 when unsupported, 32000 when supported (NTFS allows 32767; keep headroom).
     * Best-effort: any failure means the conservative answer; probe leftovers under .staging are
     * removed here and, failing that, by the run's end-of-run sweep.
     */
    private static int probePathLimit(Path staging) {
        Path root = staging.resolve("lp-probe");
        try {
            Files.createDirectories(root);
            Path deep = root;
            while (deep.toString().length() < 280) {
                deep = deep.resolve("lp0123456789abcdef");
            }
            Files.createDirectories(deep);
            Path probe = deep.resolve("probe.txt");
            Files.writeString(probe, "x");
            boolean ok = "x".equals(Files.readString(probe));
            try {
                Files.deleteIfExists(probe);
            } catch (IOException ignore) {
                // best effort
            }
            for (Path d = deep; d != null && d.startsWith(root); d = d.getParent()) {
                try {
                    Files.deleteIfExists(d);
                } catch (IOException ignore) {
                    // best effort
                }
            }
            return ok ? 32000 : 259;
        } catch (IOException | RuntimeException unsupported) {
            return 259;
        }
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

    // ------------------------------------------------------------------ resume markers

    /** Dir under {@code --out} holding one marker per completed version. Dot-prefixed so it
     *  never lands inside a restored share's tree, and easy to spot (and clear) by hand. */
    private static final String STATE_DIR = ".hbjava-state";

    /** What one completed version wrote, under which options, and when. */
    private record ResumeMarker(String folder, String fingerprint, int extracted, long bytes,
                                String completed) {
    }

    /** One version's execute-pass decision: seed the baseline, process it, or skip it as resumed. */
    private record VersionPlan(BackupVersion v, String folder, boolean seed,
                               boolean resumable, boolean needsBaseline) {
    }

    /**
     * Fingerprint of everything that changes what a version's folder contains: the archive and
     * the live-dedup settings. A marker written under different settings does not authorize a
     * skip - the folder may be missing files a different {@code --live}/{@code --exact-live}/
     * {@code --no-self-dedup} run would have written, or contain copies this one would have
     * deduped. Range flags ({@code --from}/{@code --to}) are deliberately NOT part of it: they
     * choose which versions to walk, not what a walked version contains.
     */
    private static String resumeFingerprint(Path archive, Options opts) {
        StringBuilder sb = new StringBuilder();
        sb.append("archive=").append(archive.toAbsolutePath().normalize()).append('\n');
        List<LiveMap> maps = new ArrayList<>(opts.liveMaps());
        maps.sort(Comparator.comparing(LiveMap::prefix));
        for (LiveMap m : maps) {
            sb.append("live=").append(m.prefix()).append('=')
                    .append(m.liveDir().toAbsolutePath().normalize()).append('\n');
        }
        sb.append("exactLive=").append(opts.exactLive()).append('\n');
        sb.append("selfDedup=").append(opts.selfDedup()).append('\n');
        return sha256Hex(sb.toString());
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Load every {@code v<id>.done} marker. Malformed or unreadable markers are dropped with a
     * warning (their versions simply re-walk) - marker trouble must never kill a run.
     */
    private static Map<Long, ResumeMarker> loadResumeMarkers(Path out) {
        Map<Long, ResumeMarker> markers = new HashMap<>();
        Path stateDir = out.resolve(STATE_DIR);
        if (!Files.isDirectory(stateDir)) {
            return markers;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(stateDir, "v*.done")) {
            for (Path f : ds) {
                String name = f.getFileName().toString();
                try {
                    long id = Long.parseLong(name.substring(1, name.length() - ".done".length()));
                    Map<String, String> kv = new HashMap<>();
                    for (String line : Files.readAllLines(f)) {
                        int eq = line.indexOf('=');
                        if (eq > 0) {
                            kv.put(line.substring(0, eq), line.substring(eq + 1));
                        }
                    }
                    String folder = kv.get("folder");
                    String fingerprint = kv.get("fingerprint");
                    if (folder == null || fingerprint == null) {
                        throw new IOException("marker is missing folder/fingerprint");
                    }
                    markers.put(id, new ResumeMarker(folder, fingerprint,
                            Integer.parseInt(kv.getOrDefault("extracted", "0")),
                            Long.parseLong(kv.getOrDefault("bytes", "0")),
                            kv.getOrDefault("completed", "?")));
                } catch (IOException | RuntimeException bad) {
                    System.err.printf("warning: ignoring malformed resume marker %s (%s)%n",
                            name, bad.getMessage());
                }
            }
        } catch (IOException e) {
            System.err.printf("warning: could not read resume markers from %s (%s)"
                    + " - all versions will be re-walked%n", stateDir, e.getMessage());
            return Map.of();
        }
        return markers;
    }

    /** A marker authorizes a skip only when it matches the current options fingerprint AND the
     *  folder it names is still on disk (a deleted folder means the output is gone: re-walk). */
    private static boolean isResumable(ResumeMarker m, String folder, String fingerprint, Path out) {
        return m != null
                && m.fingerprint().equals(fingerprint)
                && m.folder().equals(folder)
                && Files.isDirectory(out.resolve(folder));
    }

    /**
     * Record a completed version AFTER its last file commits, via temp file + move (a fully
     * written marker either appears or does not - no partial state). Dry-run never writes
     * markers. A failure here is a warning, not an error: the version's output is complete and
     * the next run simply re-walks it (per-file size-trust makes that cheap), so the safe
     * direction to fail in is always "re-walk".
     */
    private static void writeResumeMarker(Options opts, String fingerprint, BackupVersion v,
                                          String folder, VersionStat stat) {
        if (opts.dryRun()) {
            return;
        }
        try {
            Path stateDir = opts.out().resolve(STATE_DIR);
            Files.createDirectories(stateDir);
            Path marker = stateDir.resolve("v" + v.id() + ".done");
            Path tmp = stateDir.resolve("v" + v.id() + ".done." + UUID.randomUUID() + ".tmp");
            Files.writeString(tmp, "version=" + v.id() + "\n"
                    + "folder=" + folder + "\n"
                    + "fingerprint=" + fingerprint + "\n"
                    + "extracted=" + stat.extracted() + "\n"
                    + "bytes=" + stat.bytes() + "\n"
                    + "completed=" + Instant.now() + "\n");
            Files.move(tmp, marker, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.printf("warning: could not write resume marker for version %d (%s)"
                    + " - the next run will re-walk it%n", v.id(), e.getMessage());
        }
    }

    /** Mutable per-version counters. Atomic: async file processing increments these
     *  concurrently off the fork-join pool, where a plain int++ would lose updates. Reads
     *  happen after allOf().join() (a happens-before edge), so .get() there sees final counts. */
    private static final class VersionAgg {
        final AtomicInteger candidates = new AtomicInteger();
        final AtomicInteger extracted = new AtomicInteger();
        final AtomicInteger skippedLive = new AtomicInteger();
        final AtomicInteger skippedSelfDup = new AtomicInteger();
        final AtomicInteger skippedExisting = new AtomicInteger();
        final AtomicInteger renamedCollision = new AtomicInteger();
        final AtomicInteger skippedTooLong = new AtomicInteger();
        final AtomicInteger skippedUnsupported = new AtomicInteger();
        final AtomicInteger skippedCorrupt = new AtomicInteger();
        final AtomicLong bytes = new AtomicLong();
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

    /**
     * Writes every byte to two sinks. Used by {@link #main} to tee stdout and stderr into the
     * run log: the console keeps its normal streams, the log file gets everything, in order.
     */
    static final class TeeOutputStream extends OutputStream {
        private final OutputStream first;
        private final OutputStream second;

        TeeOutputStream(OutputStream first, OutputStream second) {
            this.first = first;
            this.second = second;
        }

        @Override
        public void write(int b) throws IOException {
            first.write(b);
            second.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            first.write(b, off, len);
            second.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            first.flush();
            second.flush();
        }

        @Override
        public void close() throws IOException {
            first.close();
            second.close();
        }
    }

    /**
     * Prepends a {@code [HH:mm:ss.SSS]} wall-clock stamp to each line written through it, so
     * a long - or stalled - run's log shows when each event happened and how big the gaps
     * between consecutive lines are. Buffers the current line and emits {@code stamp + line}
     * as soon as the newline arrives - so a line written in chunks (printf, or a flush
     * landing mid-line) still gets exactly one stamp; a trailing partial line is emitted
     * (stamped, with no newline added) on close. The line's own bytes pass through untouched -
     * only the ASCII stamp is prepended - so multi-byte UTF-8 content is preserved. Sits
     * between the logging PrintStream and its sink (the console tee and/or the run log), so
     * every existing print site is stamped without per-call changes. Writes arrive through a
     * synchronized PrintStream (which serializes them); the methods are synchronized here as
     * well for direct-use safety.
     */
    static final class TimestampedOutputStream extends FilterOutputStream {
        private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        TimestampedOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public synchronized void write(int b) throws IOException {
            if (b == '\n') {
                emitLine();
            } else {
                buf.write(b);
            }
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) throws IOException {
            for (int i = 0; i < len; i++) {
                write(b[off + i]);
            }
        }

        @Override
        public synchronized void flush() throws IOException {
            out.flush();
        }

        @Override
        public synchronized void close() throws IOException {
            if (buf.size() > 0) {
                writePrefix();
                buf.writeTo(out);
                buf.reset();
            }
            out.flush();
            out.close();
        }

        /** Writes the buffered line prefixed with its stamp, then the terminating newline. */
        private void emitLine() throws IOException {
            if (buf.size() > 0) {
                writePrefix();
                buf.writeTo(out);
            }
            out.write('\n');
            buf.reset();
        }

        private void writePrefix() throws IOException {
            out.write(("[" + STAMP.format(LocalTime.now()) + "] ")
                    .getBytes(StandardCharsets.UTF_8));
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
        int statThreads = 0;
        boolean force = false;
        Path archive = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--dry-run" -> dryRun = true;
                case "--allow-incomplete" -> allowIncomplete = true;
                case "--no-self-dedup" -> selfDedup = false;
                case "--verbose" -> verbose = true;
                case "--exact-live" -> exactLive = true;
                case "--force" -> force = true;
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
                case "--stat-threads" -> {
                    if (++i >= args.length) {
                        throw new IllegalArgumentException("--stat-threads needs a thread count");
                    }
                    statThreads = Integer.parseInt(args[i]);
                    if (statThreads <= 0) {
                        throw new IllegalArgumentException(
                                "--stat-threads wants a positive count, got '" + args[i] + "'");
                    }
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
        return new Parsed(new Options(out, maps, from, to, dryRun, allowIncomplete, selfDedup,
                verbose, exactLive, onCorrupt, out.resolve("hbjava.log"), statThreads, force), archive);
    }
}