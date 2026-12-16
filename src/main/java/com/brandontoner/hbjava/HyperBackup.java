package com.brandontoner.hbjava;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Read-only parser for Synology Hyper Backup ({@code .hbk}) archives - the Java equivalent of
 * hbkit's {@code archive} module.
 *
 * <p>Open an archive with {@link #open(Path)}, inspect versions and shares, then either walk the
 * tree with an {@link ArchiveVisitor} or pull individual files with {@link #extract(ArchiveEntry,
 * OutputStream)} / {@link #readBytes(ArchiveEntry)}. Every chunk payload is verified (CRC32 on the
 * bucket index record, MD5 on the decoded chunk): a chunk that does not verify is a loud error,
 * never silently wrong bytes.
 *
 * <p>Client-side encrypted archives are detected and rejected with {@link NeedPasswordException};
 * decryption is Phase 2 (see {@link CryptoProvider} and {@code RESUME.md}).
 *
 * <p>Instances are not thread-safe; use one per thread. Close releases file handles.
 */
public final class HyperBackup implements Closeable {

    private static final Pattern MOMENT =
            Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})(?:[ T](\\d{2}):(\\d{2})(?::(\\d{2}))?)?");
    private static final Pattern VERSION_DB = Pattern.compile("^(\\d+)\\.db(?:\\.\\d+)?$");

    private final Path root;
    private final Path configDir;
    private final Path pool;
    private final Map<String, String> taskConfig;
    private final boolean encrypted;
    private final boolean storedFirst;
    private final CryptoProvider crypto; // nullable until Phase 2
    private final ShardFamily virtualFile;
    private final ShardFamily chunkIndex;
    private final Map<Integer, Path> fileChunkDirs;
    private final ChunkReader chunks;

    private Map<String, String> shareDirs; // display name -> actual directory name under @Share
    private List<BackupVersion> versionsCache;
    private Integer explicitVersion;
    private Integer selectedMemo;
    private boolean selectedSet;

    private HyperBackup(Path path, CryptoProvider crypto) throws IOException {
        this.root = Fs.findArchiveRoot(path);
        this.taskConfig = TaskConfig.load(root);
        this.encrypted = "true".equalsIgnoreCase(taskConfig.getOrDefault("enable_data_encrypt", "false"));
        if (encrypted && crypto == null) {
            throw new NeedPasswordException(
                    "the archive is client-side encrypted; hbjava cannot decrypt it yet "
                            + "(Phase 2 - see RESUME.md)");
        }
        this.crypto = crypto;
        this.storedFirst = "0".equals(taskConfig.getOrDefault("data_compress_type", ""));
        this.configDir = root.resolve("Config");
        this.pool = findPool();
        this.virtualFile = new ShardFamily(configDir.resolve("virtual_file.index"));
        if (virtualFile.recordSize != 56) {
            virtualFile.close();
            throw new UnsupportedArchiveException(
                    "virtual_file record size " + virtualFile.recordSize + ", expected 56");
        }
        this.chunkIndex = new ShardFamily(root.resolve("Pool").resolve("chunk_index"));
        if (chunkIndex.recordSize != 16 && chunkIndex.recordSize != 29) {
            virtualFile.close();
            chunkIndex.close();
            throw new UnsupportedArchiveException(
                    "chunk_index record size " + chunkIndex.recordSize + ", expected 16 or 29");
        }
        this.fileChunkDirs = findFileChunkDirs();
        this.chunks = new ChunkReader(virtualFile, chunkIndex, fileChunkDirs, pool, storedFirst, crypto);
    }

    /** Open the archive at {@code path} (the {@code .hbk} directory, a {@code .bkpi} file inside it, or a parent). */
    public static HyperBackup open(Path path) throws IOException {
        return new HyperBackup(path, null);
    }

    /** Open with a decryption provider (Phase 2 - not implemented yet; see {@link CryptoProvider}). */
    public static HyperBackup open(Path path, CryptoProvider crypto) throws IOException {
        return new HyperBackup(path, crypto);
    }

    /**
     * Whether an archive is client-side encrypted, without fully opening it. Reads only
     * {@code _Syno_TaskConfig}, so it works on archives hbjava cannot otherwise open.
     */
    public static boolean isEncrypted(Path path) throws IOException {
        Path r = Fs.findArchiveRoot(path);
        return "true".equalsIgnoreCase(TaskConfig.load(r).getOrDefault("enable_data_encrypt", "false"));
    }

    public Path root() {
        return root;
    }

    /** The parsed {@code _Syno_TaskConfig} key/value pairs (unmodifiable). */
    public Map<String, String> taskConfig() {
        return Collections.unmodifiableMap(taskConfig);
    }

    public boolean isEncrypted() {
        return encrypted;
    }

    // ------------------------------------------------------------------ versions

    /** Every backup version the archive records, in id order. */
    public List<BackupVersion> versions() throws IOException {
        if (versionsCache == null) {
            versionsCache = readVersions();
        }
        return List.copyOf(versionsCache);
    }

    private List<BackupVersion> readVersions() throws IOException {
        Path viDb;
        try {
            viDb = Fs.resolveGeneration(configDir, "version_info.db");
        } catch (HbkException e) {
            if (!Files.isDirectory(configDir)) {
                throw new UnsupportedArchiveException("cannot look for version_info.db: " + configDir);
            }
            // No version_info.db: fall back to per-share version lists (no timestamps, no status)
            Set<Integer> ids = new TreeSet<>();
            for (String s : shares()) {
                ids.addAll(shareVersions(s));
            }
            List<BackupVersion> out = new ArrayList<>();
            for (int id : ids) {
                out.add(new BackupVersion(id, null, null));
            }
            return out;
        }
        try (Connection c = Sql.openImmutable(viDb)) {
            Set<String> cols = new HashSet<>();
            try (PreparedStatement ps = c.prepareStatement("PRAGMA table_info(version_info)");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString("name"));
                }
            }
            if (!cols.containsAll(Set.of("id", "timestamp", "status"))) {
                throw new UnsupportedArchiveException(
                        "version_info in " + viDb + " lacks columns id/timestamp/status: " + cols);
            }
            List<BackupVersion> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, timestamp, status FROM version_info ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long t = rs.getLong(2);
                    String s = rs.getString(3);
                    out.add(new BackupVersion(rs.getInt(1), rs.wasNull() ? null : t, s));
                }
            }
            if (out.isEmpty()) {
                throw new UnsupportedArchiveException("the version_info table has no rows");
            }
            return out;
        } catch (SQLException e) {
            throw new UnsupportedArchiveException("cannot read version_info.db: " + e.getMessage(), e);
        }
    }

    /** Share names under {@code Config/@Share}, sorted. */
    public List<String> shares() throws IOException {
        if (shareDirs == null) {
            Map<String, String> dirs = new LinkedHashMap<>();
            Path shareDir = configDir.resolve("@Share");
            try (Stream<Path> s = Files.list(shareDir)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    String name = p.getFileName().toString();
                    if (name.startsWith("._") || !Files.isDirectory(p)) {
                        continue;
                    }
                    dirs.put(name, name);
                }
            } catch (java.nio.file.NoSuchFileException e) {
                // no @Share directory at all: no shares
            }
            shareDirs = dirs;
        }
        return shareDirs.keySet().stream().sorted().toList();
    }

    /** Version ids that have a file-list database for {@code share}, ascending. */
    public List<Integer> shareVersions(String share) throws IOException {
        String dirName = shareDirName(share);
        Path d = configDir.resolve("@Share").resolve(dirName);
        List<Integer> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(d)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String name = p.getFileName().toString();
                if (name.startsWith("._") || name.startsWith("complete_list")) {
                    continue;
                }
                Matcher m = VERSION_DB.matcher(name);
                if (m.matches()) {
                    out.add(Integer.parseInt(m.group(1)));
                }
            }
        } catch (java.nio.file.NoSuchFileException e) {
            // empty share: no version dbs
        }
        Collections.sort(out);
        return out;
    }

    private String shareDirName(String share) throws IOException {
        shares(); // populate
        String name = shareDirs.get(share);
        if (name == null) {
            throw new HbkException("share " + share + " is not in the archive (have: " + shareDirs.keySet() + ")");
        }
        return name;
    }

    /**
     * The version {@link #entries(String)} and {@link #walk(ArchiveVisitor)} read by default:
     * the newest complete version, or - for archives without a version database - the newest
     * version list of each share.
     */
    private Integer selectedVersion() throws IOException {
        if (explicitVersion != null) {
            return explicitVersion;
        }
        if (!selectedSet) {
            selectedSet = true;
            List<BackupVersion> vs = versions();
            boolean anyStatus = vs.stream().anyMatch(v -> v.status() != null);
            if (vs.isEmpty() || !anyStatus) {
                selectedMemo = null; // per-share fallback
            } else {
                selectedMemo = null;
                for (int i = vs.size() - 1; i >= 0; i--) {
                    if (!Boolean.FALSE.equals(vs.get(i).complete())) {
                        selectedMemo = vs.get(i).id();
                        break;
                    }
                }
                if (selectedMemo == null) {
                    throw new VersionNotFoundException(
                            "no complete version in this archive; select one with "
                                    + "selectVersion(id, true) to read unfinished file lists anyway");
                }
            }
        }
        return selectedMemo;
    }

    /** The version id to read for {@code share}: the selected one, or the share's newest. */
    private int shareVersion(String share) throws IOException {
        Integer vid = selectedVersion();
        List<Integer> have = shareVersions(share);
        if (vid != null) {
            if (!have.contains(vid)) {
                throw new HbkException("share " + share + " is not in version " + vid);
            }
            return vid;
        }
        if (have.isEmpty()) {
            throw new HbkException("no version db in "
                    + configDir.resolve("@Share").resolve(shareDirName(share)));
        }
        return have.get(have.size() - 1);
    }

    /**
     * Select a backup version explicitly by id.
     *
     * @throws VersionNotFoundException if the version does not exist, has no file lists, or is not
     *                                  complete (see {@link #selectVersion(int, boolean)})
     */
    public void selectVersion(int id) throws IOException {
        resolveVersion(Integer.toString(id), false);
    }

    /**
     * Select a backup version by id.
     *
     * @param allowIncomplete read unfinished versions too (Hyper Backup keeps file lists for
     *                        versions that never finished)
     */
    public void selectVersion(int id, boolean allowIncomplete) throws IOException {
        resolveVersion(Integer.toString(id), allowIncomplete);
    }

    /**
     * Select a backup version by selector: a version number, or {@code @YYYY-MM-DD[ HH:MM[:SS]]}
     * meaning "the newest complete version not later than that moment" (local time; a bare date
     * runs to the next local midnight).
     *
     * @throws InvalidVersionSpecException if the selector is neither a number nor an {@code @} date
     * @throws VersionNotFoundException    if the version does not exist or no version matches the date
     */
    public void selectVersion(String spec) throws IOException {
        resolveVersion(spec, false);
    }

    /** As {@link #selectVersion(String)}, but unfinished versions are acceptable. */
    public void selectVersion(String spec, boolean allowIncomplete) throws IOException {
        resolveVersion(spec, allowIncomplete);
    }

    private void resolveVersion(String spec, boolean allowIncomplete) throws IOException {
        String text = spec == null ? null : spec.strip();
        List<BackupVersion> vs = versions();
        Set<String> shareSet = new HashSet<>(shares());
        List<BackupVersion> listed = new ArrayList<>();
        Set<Integer> present = new HashSet<>();
        for (BackupVersion v : vs) {
            if (shareSet.isEmpty()) {
                listed.add(v);
            } else {
                boolean has = false;
                for (String s : shareSet) {
                    if (shareVersions(s).contains(v.id())) {
                        has = true;
                        break;
                    }
                }
                if (has) {
                    listed.add(v);
                    present.add(v.id());
                }
            }
        }
        List<BackupVersion> usable = new ArrayList<>();
        for (BackupVersion v : listed) {
            if (allowIncomplete || !Boolean.FALSE.equals(v.complete())) {
                usable.add(v);
            }
        }
        int chosen;
        if (text == null) {
            if (usable.isEmpty()) {
                throw new VersionNotFoundException(
                        "no complete version in this archive; pass allowIncomplete to read unfinished file lists");
            }
            chosen = usable.get(usable.size() - 1).id();
        } else if (text.startsWith("@")) {
            long cutoff = parseMoment(text.substring(1));
            boolean anyDate = vs.stream().anyMatch(v -> v.timestamp() != null);
            if (!vs.isEmpty() && !anyDate) {
                throw new VersionNotFoundException("no version dates in this archive");
            }
            BackupVersion best = null;
            for (BackupVersion v : usable) {
                if (v.timestamp() == null || v.timestamp() > cutoff) {
                    continue;
                }
                if (best == null || compareByTimeThenId(v, best) > 0) {
                    best = v;
                }
            }
            if (best == null) {
                throw new VersionNotFoundException("no version on or before " + text);
            }
            chosen = best.id();
        } else {
            if (!text.chars().allMatch(c -> c < 128 && Character.isDigit(c)) || text.isEmpty()) {
                throw new InvalidVersionSpecException(
                        "'" + spec + "': not a version number or '@' date");
            }
            int want;
            try {
                want = Integer.parseInt(text);
            } catch (NumberFormatException e) {
                throw new InvalidVersionSpecException(
                        "'" + spec + "': version number out of range");
            }
            BackupVersion found = null;
            for (BackupVersion v : vs) {
                if (v.id() == want) {
                    found = v;
                    break;
                }
            }
            if (found == null) {
                throw new VersionNotFoundException("version " + want + " does not exist (versions: "
                        + vs.stream().map(BackupVersion::id).toList() + ")");
            }
            if (!shareSet.isEmpty() && !present.contains(want)) {
                throw new VersionNotFoundException(
                        "version " + want + " has no file lists in this archive");
            }
            if (Boolean.FALSE.equals(found.complete()) && !allowIncomplete) {
                throw new VersionNotFoundException("version " + want + " is not complete (status '"
                        + found.status() + "'); select it anyway with selectVersion(" + want + ", true)");
            }
            chosen = want;
        }
        explicitVersion = chosen;
        selectedMemo = null;
        selectedSet = false;
    }

    private static int compareByTimeThenId(BackupVersion a, BackupVersion b) {
        int c = Long.compare(a.timestamp(), b.timestamp());
        return c != 0 ? c : Integer.compare(a.id(), b.id());
    }

    /**
     * {@code 'YYYY-MM-DD[ HH:MM[:SS]]'} (or with {@code T}) in local time, returned as the last
     * unix second it covers: a bare date runs to the next local midnight (23 or 25 hours on a DST
     * change), a minute to {@code :59}, a second is exact.
     *
     * @throws InvalidVersionSpecException for anything else
     */
    static long parseMoment(String text) throws InvalidVersionSpecException {
        text = text.strip();
        Matcher m = MOMENT.matcher(text);
        if (!m.matches()) {
            throw new InvalidVersionSpecException(
                    "not a date: '" + text + "' (want YYYY-MM-DD[ HH:MM[:SS]])");
        }
        ZoneId zone = ZoneId.systemDefault();
        try {
            LocalDate day = LocalDate.of(Integer.parseInt(m.group(1)),
                    Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            if (m.group(4) == null) {
                return day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1;
            }
            int ss = m.group(6) == null ? 0 : Integer.parseInt(m.group(6));
            LocalDateTime start = LocalDateTime.of(day, LocalTime.of(
                    Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), ss));
            long span = m.group(6) != null ? 1 : 60;
            return start.atZone(zone).toEpochSecond() + span - 1;
        } catch (DateTimeException e) {
            throw new InvalidVersionSpecException(
                    "not a date: '" + text + "' (want YYYY-MM-DD[ HH:MM[:SS]])");
        }
    }

    // ------------------------------------------------------------------ entries & extraction

    /**
     * The file tree of {@code share} in the selected version, depth-first and pre-order
     * (directories before their contents; Synology metadata pruned).
     */
    public List<ArchiveEntry> entries(String share) throws IOException {
        requireUnlocked();
        int vid = shareVersion(share);
        Path db = shareDb(share, vid);
        return EntryTree.read(db, share, crypto == null ? null : crypto::decryptName);
    }

    /**
     * The file tree of {@code share} in a specific version id, without changing the selected
     * version (what {@link RestoreDeltas} needs to walk history). Depth-first, pre-order,
     * sidecars pruned - same contract as {@link #entries(String)}.
     *
     * @throws HbkException if the share has no file list for {@code versionId}
     */
    public List<ArchiveEntry> entries(String share, int versionId) throws IOException {
        requireUnlocked();
        if (!shareVersions(share).contains(versionId)) {
            throw new HbkException("share " + share + " has no file list for version " + versionId);
        }
        Path db = shareDb(share, versionId);
        return EntryTree.read(db, share, crypto == null ? null : crypto::decryptName);
    }

    /** Walk every share in the selected version, invoking {@code visitor} for each entry. */
    public void walk(ArchiveVisitor visitor) throws IOException {
        for (String share : shares()) {
            visitor.visitShare(share);
            for (ArchiveEntry e : entries(share)) {
                if (e.directory()) {
                    visitor.visitDirectory(e);
                } else {
                    visitor.visitFile(e);
                }
            }
        }
    }

    /**
     * Extract one file's contents into {@code out}, verifying every chunk (CRC32 + MD5).
     * The stream is not closed by this method.
     *
     * @throws CorruptDataException if any chunk fails verification, the rebuilt size differs,
     *     or a chunk-list pointer references a file_chunk shard the archive does not have
     */
    public void extract(ArchiveEntry entry, OutputStream out) throws IOException {
        extract(entry, out, true);
    }

    /**
     * Extract one file's contents with verification on or off. Verification off still refuses
     * undecodable data (no candidate matches the recorded lengths) - it only skips the checksum
     * comparison, which is useful for archives whose MD5s were computed differently.
     */
    public void extract(ArchiveEntry entry, OutputStream out, boolean verify) throws IOException {
        requireUnlocked();
        if (entry.directory()) {
            throw new HbkException("entry is a directory: " + entry.path());
        }
        Long ovf = entry.virtualFileOffset();
        if (ovf == null) {
            throw new HbkException("entry has no chunk list: " + entry.path());
        }
        chunks.extract(ovf, entry.size(), verify, out);
    }

    /** Read one file's full contents into memory (see {@link #extract}). */
    public byte[] readBytes(ArchiveEntry entry) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        extract(entry, bos);
        return bos.toByteArray();
    }

    /**
     * Number of chunks recovered despite a bad bucket-index CRC32 (corruption confined to the index
     * record's CRC field; the extracted bytes are MD5-verified and correct). A rising count means
     * the archive has damaged index records, not that extraction failed.
     */
    public long recoveredChunks() {
        return chunks.recoveredChunks();
    }

    private void requireUnlocked() throws IOException {
        if (encrypted && crypto == null) {
            throw new NeedPasswordException(
                    "the archive is client-side encrypted; hbjava cannot decrypt it yet "
                            + "(Phase 2 - see RESUME.md)");
        }
    }

    private Path shareDb(String share, int version) throws IOException {
        Path d = configDir.resolve("@Share").resolve(shareDirName(share));
        return Fs.resolveGeneration(d, version + ".db");
    }

    // ------------------------------------------------------------------ layout discovery

    private Path findPool() throws IOException {
        Path poolRoot = root.resolve("Pool");
        List<Integer> numbered = new ArrayList<>();
        try (Stream<Path> s = Files.list(poolRoot)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String name = p.getFileName().toString();
                if (name.startsWith("._") || !Files.isDirectory(p)) {
                    continue;
                }
                try {
                    numbered.add(Integer.parseInt(name));
                } catch (NumberFormatException ignored) {
                    // chunk_index, file_pool and any other non-numbered directories
                }
            }
        }
        if (numbered.isEmpty()) {
            throw new HbkException("no numbered pool directory under " + poolRoot);
        }
        Collections.sort(numbered);
        return poolRoot.resolve(String.valueOf(numbered.get(0)));
    }

    private Map<Integer, Path> findFileChunkDirs() throws IOException {
        Map<Integer, Path> dirs = new LinkedHashMap<>();
        Pattern p = Pattern.compile("^file_chunk(\\d+)\\.index$");
        try (Stream<Path> s = Files.list(configDir)) {
            for (Path d : (Iterable<Path>) s::iterator) {
                String name = d.getFileName().toString();
                if (name.startsWith("._") || !Files.isDirectory(d)) {
                    continue;
                }
                Matcher m = p.matcher(name);
                if (m.matches()) {
                    dirs.put(Integer.parseInt(m.group(1)), d);
                }
            }
        }
        if (dirs.isEmpty()) {
            throw new HbkException("no file_chunk<N>.index directories in " + configDir);
        }
        return dirs;
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        try {
            chunks.close();
        } catch (IOException e) {
            first = e;
        }
        for (ShardFamily sf : List.of(virtualFile, chunkIndex)) {
            try {
                sf.close();
            } catch (IOException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }
}