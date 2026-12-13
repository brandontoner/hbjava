package com.brandontoner.hbjava;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads one {@code Config/@Share/<share>/<version>.db} file tree and flattens it depth-first.
 *
 * <p>The database stores a flat {@code version_list} table keyed by opaque 20-byte node ids
 * ({@code name_id_v2} / {@code pname_id_v2}); rows whose parent is absent or self-referential hang
 * off the virtual share root. Synology metadata rows are pruned (hbkit's {@code is_sidecar}).
 */
final class EntryTree {

    /** Decrypts stored filename components; may throw {@link IOException} on bad ciphertext. */
    @FunctionalInterface
    interface NameDecryptor {
        String apply(String stored) throws IOException;
    }

    /** Wrapper giving byte[] value semantics for map keys. */
    private record NodeKey(byte[] id) {
        @Override
        public int hashCode() {
            return Arrays.hashCode(id);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof NodeKey other && Arrays.equals(id, other.id);
        }
    }

    private record Row(NodeKey id, NodeKey parent, String name, long size, int mode, long mtime, Long ovf) {
        boolean isDir() {
            return ArchiveEntry.isDirMode(mode);
        }
    }

    private static final Comparator<Row> CHILD_ORDER =
            Comparator.comparing((Row r) -> r.isDir() ? 0 : 1)
                    .thenComparing(r -> r.name(), String.CASE_INSENSITIVE_ORDER);

    private EntryTree() {
    }

    /**
     * Read the tree and return its entries in depth-first, pre-order (directories before their
     * contents; within a directory, directories first, then case-insensitive by name).
     *
     * @param nameDecryptor decrypts stored filename components (encrypted archives), or {@code null}
     *                      for plain-text archives
     */
    static List<ArchiveEntry> read(Path shareDb, String share, NameDecryptor nameDecryptor)
            throws IOException {
        List<Row> rows = query(shareDb);
        Map<NodeKey, Row> byId = new HashMap<>();
        for (Row r : rows) {
            byId.put(r.id(), r);
        }
        Map<NodeKey, List<Row>> children = new HashMap<>();
        for (Row r : rows) {
            NodeKey parent = r.parent();
            if (parent == null || !byId.containsKey(parent) || parent.equals(r.id())) {
                parent = null; // virtual share root
            }
            children.computeIfAbsent(parent, k -> new ArrayList<>()).add(r);
        }
        for (List<Row> kids : children.values()) {
            kids.sort(CHILD_ORDER);
        }

        List<ArchiveEntry> out = new ArrayList<>();
        Set<NodeKey> seen = new HashSet<>(); // defensive: a cycle in a corrupt db must not hang us
        walk(null, "", children, byId, share, nameDecryptor, seen, out);
        return out;
    }

    private static void walk(NodeKey parent, String prefix, Map<NodeKey, List<Row>> children,
                             Map<NodeKey, Row> byId, String share, NameDecryptor nameDecryptor,
                             Set<NodeKey> seen, List<ArchiveEntry> out) throws IOException {
        List<Row> kids = children.get(parent);
        if (kids == null) {
            return;
        }
        for (Row r : kids) {
            if (!seen.add(r.id())) {
                continue; // cycle: visit once
            }
            String name = decodeName(r.name(), nameDecryptor);
            if (Fs.isSidecar(name)) {
                continue; // prune @eaDir / @SynoEAStream / @SynoResource subtrees
            }
            String path = prefix.isEmpty() ? name : prefix + "/" + name;
            boolean dir = r.isDir();
            out.add(new ArchiveEntry(share, path, dir, r.size(), r.mode(), r.mtime(), dir ? null : r.ovf()));
            if (dir) {
                walk(r.id(), path, children, byId, share, nameDecryptor, seen, out);
            }
        }
    }

    private static String decodeName(String stored, NameDecryptor decryptor) throws IOException {
        if (decryptor == null) {
            return stored;
        }
        try {
            return decryptor.apply(stored);
        } catch (IOException e) {
            // hbkit keeps the row and flags the name rather than aborting the walk
            String head = stored.length() > 16 ? stored.substring(0, 16) : stored;
            return "<undecryptable:" + head + ">";
        }
    }

    private static List<Row> query(Path shareDb) throws IOException {
        try (Connection c = Sql.openImmutable(shareDb)) {
            Set<String> cols = new HashSet<>();
            try (PreparedStatement ps = c.prepareStatement("PRAGMA table_info(version_list)");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString("name"));
                }
            }
            if (!cols.containsAll(Set.of("name_id_v2", "pname_id_v2", "off_virtual_file", "file_name"))) {
                throw new UnsupportedArchiveException(
                        "version_list in " + shareDb + " lacks expected columns: " + cols);
            }
            List<Row> rows = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT name_id_v2, pname_id_v2, off_virtual_file, file_name, size, mode, mtime_sec "
                            + "FROM version_list");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    byte[] id = rs.getBytes(1);
                    byte[] parentId = rs.getBytes(2);
                    Long ovf = rs.getObject(3) == null ? null : ((Number) rs.getObject(3)).longValue();
                    String name = rs.getString(4);
                    long size = rs.getLong(5);   // 0 when NULL
                    int mode = rs.getInt(6);     // 0 when NULL
                    long mtime = rs.getLong(7);  // 0 when NULL
                    if (id == null || name == null) {
                        continue; // a row without id or name cannot be placed in a tree
                    }
                    rows.add(new Row(new NodeKey(id), parentId == null ? null : new NodeKey(parentId),
                            name, size, mode, mtime, ovf));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new HbkException("cannot read " + shareDb + ": " + e.getMessage(), e);
        }
    }
}