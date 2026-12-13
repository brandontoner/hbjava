package com.brandontoner.hbjava;

/**
 * One backup version recorded by the archive.
 *
 * @param id        version number as used in {@code Config/@Share/<share>/<id>.db} filenames
 * @param timestamp backup time as unix seconds, or {@code null} when the archive did not record it
 *                  (archives without {@code Config/version_info.db} fall back to per-share version
 *                  lists, which carry no timestamps)
 * @param status    status string as recorded by Hyper Backup, e.g. {@code "Complete"}, or
 *                  {@code null} when unknown
 */
public record BackupVersion(int id, Long timestamp, String status) {

    /**
     * Whether this version is a complete (finished) backup: {@code true} only for status
     * {@code "Complete"}, {@code false} for any other recorded status, {@code null} when the
     * archive does not record a status for it.
     */
    public Boolean complete() {
        return status == null ? null : "Complete".equals(status);
    }
}