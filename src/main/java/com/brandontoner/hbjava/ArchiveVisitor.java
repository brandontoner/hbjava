package com.brandontoner.hbjava;

import java.io.IOException;

/**
 * Callback interface invoked while a {@link HyperBackup#walk(ArchiveVisitor)} walks the archive.
 *
 * <p>Callbacks fire in depth-first, pre-order: a directory is visited before its contents, and
 * Synology metadata ({@code @eaDir}, {@code @SynoEAStream}, {@code @SynoResource} sidecars) is
 * pruned, so a visitor sees only user data. Shares are visited in alphabetical order.
 *
 * <p>To restore a file's contents from {@link #visitFile}, call
 * {@link HyperBackup#extract(ArchiveEntry, java.io.OutputStream)} (or
 * {@link HyperBackup#readBytes(ArchiveEntry)}) on the archive that is walking:
 *
 * <pre>{@code
 * archive.walk(new ArchiveVisitor() {
 *     public void visitFile(ArchiveEntry file) throws IOException {
 *         Path target = outDir.resolve(file.share()).resolve(file.path());
 *         Files.createDirectories(target.getParent());
 *         try (OutputStream os = Files.newOutputStream(target)) {
 *             archive.extract(file, os);
 *         }
 *     }
 * });
 * }</pre>
 *
 * <p>Exceptions thrown from a callback abort the walk and are propagated to the caller.
 */
public interface ArchiveVisitor {

    /** Invoked once per share, before any of that share's entries. */
    default void visitShare(String share) throws IOException {
    }

    /** Invoked for each directory, before its contents. */
    default void visitDirectory(ArchiveEntry dir) throws IOException {
    }

    /**
     * Invoked for each file. Pull the contents with
     * {@link HyperBackup#extract(ArchiveEntry, java.io.OutputStream)} or
     * {@link HyperBackup#readBytes(ArchiveEntry)} on the walking archive.
     */
    void visitFile(ArchiveEntry file) throws IOException;
}