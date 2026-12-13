package com.brandontoner.hbjava;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

/** SQLite access helpers. Archive databases are opened read-only and immutable. */
final class Sql {

    private Sql() {
    }

    /**
     * Open an archive database the way hbkit does: SQLite URI filename with {@code immutable=1},
     * so SQLite never writes (no journal/WAL sidecars), never takes locks, and ignores any
     * {@code -wal}/{@code -shm} files - the main database file is the source of truth.
     *
     * <p>Falls back to a plain read-only open if the URI form is rejected (older SQLite builds
     * without {@code immutable} support).
     */
    static Connection openImmutable(Path db) throws IOException {
        String path = db.toAbsolutePath().toString().replace('\\', '/');
        // "file:///C:/..." on Windows, "file:///home/..." elsewhere - unambiguous authority.
        String url = "jdbc:sqlite:file://" + (path.startsWith("/") ? "" : "/")
                + encodeUriPath(path) + "?immutable=1";
        SQLiteConfig cfg = new SQLiteConfig();
        cfg.setOpenMode(SQLiteOpenMode.OPEN_URI);
        Properties props = cfg.toProperties();
        try {
            return DriverManager.getConnection(url, props);
        } catch (SQLException e) {
            SQLiteConfig ro = new SQLiteConfig();
            ro.setReadOnly(true);
            try {
                return DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath(), ro.toProperties());
            } catch (SQLException e2) {
                throw new HbkException("cannot open " + db + ": " + e2.getMessage(), e2);
            }
        }
    }

    /** Percent-encode characters that are not safe inside a SQLite {@code file:} URI path. */
    private static String encodeUriPath(String path) {
        StringBuilder sb = new StringBuilder(path.length() + 16);
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            boolean safe = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '/' || c == '.' || c == '_' || c == '-' || c == '~' || c == ':';
            if (safe) {
                sb.append(c);
            } else {
                sb.append('%').append(String.format("%02X", (int) c));
            }
        }
        return sb.toString();
    }
}