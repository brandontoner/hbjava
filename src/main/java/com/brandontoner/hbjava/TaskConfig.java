package com.brandontoner.hbjava;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code _Syno_TaskConfig} INI-ish file at the archive root: plain {@code key=value} lines
 * under section headers. Carries task name, compression type and the encryption flag.
 */
final class TaskConfig {

    private TaskConfig() {
    }

    /** Parse {@code _Syno_TaskConfig[.gen]}; an empty map when the file is absent. */
    static Map<String, String> load(Path archiveRoot) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        Path p;
        try {
            p = Fs.resolveGeneration(archiveRoot, "_Syno_TaskConfig");
        } catch (HbkException e) {
            return out; // absent is fine; hbkit treats a missing task config as empty too
        }
        // UTF-8 decoding replaces malformed bytes rather than failing, like hbkit's errors="replace".
        String text = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        for (String line : text.split("\r?\n")) {
            line = line.strip();
            if (line.isEmpty() || line.startsWith("[")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String key = line.substring(0, eq).strip();
            String value = line.substring(eq + 1).strip();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            out.put(key, value);
        }
        return out;
    }
}