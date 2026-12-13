package com.brandontoner.hbjava;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Filesystem-level helpers: archive discovery, generation-suffix resolution, sidecar filters. */
final class Fs {

    /** Logical shard size of an index family; records may straddle the boundary. */
    static final int SHARD_SIZE = 8 << 20;

    private static final Pattern GENERATION = Pattern.compile("\\.(\\d+)$");

    private Fs() {
    }

    /** macOS AppleDouble sidecars ({@code ._name}) are not part of the format; they pile up on exFAT. */
    static boolean isAppleDouble(String name) {
        return name.startsWith("._");
    }

    /**
     * Synology metadata that is not user data: thumbnail/resource directories and
     * extended-attribute or resource-fork streams. Pruned from walks, like hbkit does.
     */
    static boolean isSidecar(String name) {
        return name.equals("@eaDir") || name.endsWith("@SynoEAStream") || name.endsWith("@SynoResource");
    }

    /**
     * Resolve {@code base} or {@code base.<generation>} inside {@code dir}, preferring the
     * highest generation. Hyper Backup keeps old generations of metadata files around
     * (e.g. {@code version_info.db}, {@code 0.idx}); the highest generation is the live one.
     *
     * @throws HbkException if no matching file exists
     */
    static Path resolveGeneration(Path dir, String base) throws IOException {
        Path best = null;
        int bestGen = -1;
        try (Stream<Path> s = Files.list(dir)) {
            List<Path> candidates = s
                    .filter(p -> !isAppleDouble(p.getFileName().toString()))
                    .toList();
            for (Path p : candidates) {
                String name = p.getFileName().toString();
                int gen = 0;
                if (name.equals(base)) {
                    // exact match, generation 0
                } else if (name.startsWith(base + ".")) {
                    String suffix = name.substring(base.length() + 1);
                    Matcher m = Pattern.compile("^(\\d+)$").matcher(suffix);
                    if (!m.matches()) {
                        continue;
                    }
                    gen = Integer.parseInt(m.group(1));
                } else {
                    continue;
                }
                if (gen > bestGen) {
                    bestGen = gen;
                    best = p;
                }
            }
        }
        if (best == null) {
            throw new HbkException("no " + base + "[.gen] in " + dir);
        }
        return best;
    }

    /** A directory holding both {@code Pool} and {@code Config} subdirectories is an archive. */
    static boolean isArchive(Path dir) {
        return Files.isDirectory(dir.resolve("Pool")) && Files.isDirectory(dir.resolve("Config"));
    }

    /**
     * Accept the {@code .hbk} directory itself, a {@code .bkpi} marker file inside it, or a
     * parent directory containing exactly one {@code .hbk} directory.
     *
     * @throws HbkException if no archive can be found
     */
    static Path findArchiveRoot(Path path) throws IOException {
        Path p = path.toAbsolutePath();
        if (Files.isRegularFile(p)) {
            p = p.getParent();
        }
        if (isArchive(p)) {
            return p;
        }
        if (Files.isDirectory(p)) {
            try (Stream<Path> s = Files.list(p)) {
                Path found = s
                        .filter(Files::isDirectory)
                        .filter(d -> !isAppleDouble(d.getFileName().toString()))
                        .sorted(Comparator.comparing(Path::getFileName))
                        .filter(Fs::isArchive)
                        .findFirst()
                        .orElse(null);
                if (found != null) {
                    return found;
                }
            }
        }
        throw new HbkException("no Hyper Backup archive at " + p);
    }
}