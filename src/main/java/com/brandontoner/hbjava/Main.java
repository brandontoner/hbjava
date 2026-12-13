package com.brandontoner.hbjava;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Minimal command-line front for manual testing: list an archive's entries or restore them.
 *
 * <pre>
 * usage: hbjava [options] &lt;archive.hbk&gt;
 *   --list           print entries of the selected version (default)
 *   --extract DIR    restore all files of the selected version into DIR
 *   --version SPEC   version number or @YYYY-MM-DD[ HH:MM[:SS]] (default: newest complete)
 * </pre>
 */
public class Main {

    public static void main(String[] args) {
        boolean extractMode = false;
        Path outDir = null;
        String version = null;
        String archiveArg = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--list" -> { }
                case "--extract" -> {
                    extractMode = true;
                    if (++i >= args.length) {
                        fail("--extract needs a directory");
                    }
                    outDir = Path.of(args[i]);
                }
                case "--version" -> {
                    if (++i >= args.length) {
                        fail("--version needs a selector");
                    }
                    version = args[i];
                }
                default -> {
                    if (args[i].startsWith("-")) {
                        fail("unknown option: " + args[i]);
                    }
                    archiveArg = args[i];
                }
            }
        }
        if (archiveArg == null) {
            fail("usage: hbjava [--list | --extract DIR] [--version SPEC] <archive.hbk>");
        }
        try {
            run(Path.of(archiveArg), extractMode, outDir, version);
        } catch (HbkException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("error: " + e);
            System.exit(1);
        }
    }

    private static void run(Path archive, boolean extractMode, Path outDir, String version)
            throws Exception {
        try (HyperBackup hb = HyperBackup.open(archive)) {
            if (version != null) {
                hb.selectVersion(version);
            }
            System.out.println("archive: " + hb.root());
            System.out.println("versions: " + hb.versions());
            System.out.println("shares: " + hb.shares());
            for (String share : hb.shares()) {
                List<ArchiveEntry> entries = hb.entries(share);
                for (ArchiveEntry e : entries) {
                    if (!extractMode) {
                        System.out.printf("%s/%s%s  %d bytes%n", share, e.path(),
                                e.directory() ? "/" : "", e.size());
                    }
                }
                if (extractMode) {
                    restore(hb, share, entries, outDir);
                }
            }
        }
    }

    private static void restore(HyperBackup hb, String share, List<ArchiveEntry> entries, Path outDir)
            throws Exception {
        for (ArchiveEntry e : entries) {
            Path target = outDir.resolve(share).resolve(e.path());
            if (e.directory()) {
                Files.createDirectories(target);
                continue;
            }
            Files.createDirectories(target.getParent());
            try (OutputStream os = Files.newOutputStream(target)) {
                hb.extract(e, os);
            }
            System.out.println("restored " + target);
        }
    }

    private static void fail(String msg) {
        System.err.println(msg);
        System.exit(2);
    }
}