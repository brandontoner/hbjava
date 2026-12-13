package com.brandontoner.hbjava;

/**
 * One entry (file or directory) in a Hyper Backup archive's file tree.
 *
 * <p>Produced by {@link HyperBackup#entries(String)} and {@link HyperBackup#walk(ArchiveVisitor)}.
 * An entry is a value snapshot: it carries everything {@link HyperBackup#extract(ArchiveEntry, java.io.OutputStream)}
 * needs (virtual-file offset and size), so it stays usable after the walk that produced it.
 * Entries are only meaningful for the {@link HyperBackup} instance that produced them.
 *
 * @param share             share name as recorded under {@code Config/@Share/} (the {@code @}
 *                          belongs to the container directory, not to the share name)
 * @param path              path relative to the share root, slash-separated, no leading slash,
 *                          never empty for entries a walk produces
 * @param directory         true for directories
 * @param size              file size in bytes; for directories the value stored in the database
 *                          (Hyper Backup records 0)
 * @param mode              the POSIX mode word as stored in the database; {@link #isDirMode(int)}
 *                          tests the directory bit
 * @param mtimeSec          modification time as unix seconds (0 when the database did not record one)
 * @param virtualFileOffset offset into the {@code virtual_file.index} stream that describes this
 *                          file's chunk list; {@code null} for directories; {@code -1} is Hyper
 *                          Backup's whole-file-dedup sentinel, which this reader does not support
 */
public record ArchiveEntry(
        String share,
        String path,
        boolean directory,
        long size,
        int mode,
        long mtimeSec,
        Long virtualFileOffset) {

    /** Tests the database mode word the way {@code stat.S_ISDIR} does. */
    public static boolean isDirMode(int mode) {
        return (mode & 0170000) == 0040000;
    }

    /** True unless the entry is a directory. */
    public boolean isFile() {
        return !directory;
    }
}