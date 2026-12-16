# hbjava

A read-only Java library for Synology Hyper Backup (`.hbk`) archives — the Java equivalent of
[hbkit](https://github.com/brandontoner/hbkit). It lists versions and shares, walks file trees
through a callback, and extracts files byte-exactly with per-chunk CRC32/MD5 verification.

Client-side encrypted archives are detected and rejected for now; decryption is planned next
(see [`RESUME.md`](RESUME.md)).

## Usage

```java
try (HyperBackup hb = HyperBackup.open(Path.of("mybackup.hbk"))) {
    for (BackupVersion v : hb.versions()) {
        System.out.println(v.id() + " " + v.status());
    }
    hb.walk(new ArchiveVisitor() {
        @Override public void visitFile(ArchiveEntry file) throws IOException {
            try (OutputStream out = Files.newOutputStream(target(file))) {
                hb.extract(file, out);
            }
        }
    });
}
```

Version selection: `selectVersion(int)`, `selectVersion("@2026-12-01")`, or an
`allowIncomplete` overload. The default is the newest complete version.

## Delta restore

`RestoreDeltas` walks every backup version and extracts, into
`<out>/<backup-timestamp>/`, only the files that **changed since the previous version**
and are **not already present byte-identically in a live copy**:

```
gradlew restore --args="--out E:\restored --live homes/brandon=Z:\ mybackup.hbk"
```

- `--live PREFIX=DIR` (repeatable): maps an archive path prefix to its live counterpart
  (`homes/brandon=Z:\` means archive `homes/brandon/x` ↔ `Z:\x`). The live tree is **not** walked
  up front: each candidate's live counterpart is stat'd (size + mtime) the first time it is needed
  and memoized for the rest of the run, so a slow live drive is only touched for paths that
  actually come up. A candidate whose live copy matches on **size and mtime** is skipped without
  reading a byte (rsync quick-check semantics); when the size matches but the mtime differs, a
  streaming byte scan settles it, stopping at the first mismatch. `--exact-live` skips the trust
  rule and byte-scans every same-size candidate.
- Changed-since-previous is decided from `(size, mtime)` only. Hyper Backup rewrites chunk-list
  offsets (`off_virtual_file`) and ctimes for untouched files whenever it regenerates the metadata
  index — on a real archive that flags ~40% of the tree every version — so those are excluded.
- `--on-corrupt fail|skip`: what to do when an archive checksum disagrees with the data. `fail`
  (default) aborts with a stack trace plus the version and file that triggered it; `skip` logs the
  file, counts it, and carries on. Before giving up on a chunk, hbjava verifies the payload MD5
  even when the index-record CRC32 is bad — corruption confined to the CRC field (a torn write) is
  **recovered**, not failed, and the run ends with a `recovered N chunk(s)` note. Only chunks whose
  MD5 also fails are treated as corrupt.
- **Dangling chunk pointers**: a file whose chunk list points at a `file_chunk<N>.index` shard
  the archive doesn't have is archive damage, reported as corrupt — the error names the record
  (`ovf`), the raw 64-bit pointer it held, and the shard ids the archive *does* have, so the
  failure is diagnosable from the log alone. `--on-corrupt skip` covers it like any other
  checksum failure. Any *other* failure while writing a file (shard read, staging write) is
  wrapped with version + file context too — no more bare `error:` lines with no idea which file
  triggered them.
- **Run log**: the CLI tees everything it prints — progress, warnings, errors, stack traces —
  into `<out>/hbjava.log` (appending; one banner per run with the exact args). A failed or
  restarted run is diagnosable after the fact, not just while someone watches the terminal.
- Whole-file dedup entries (`off_virtual_file < 0` — content stored whole in `Pool/file_pool`)
  are **not decodable yet**: each is warned about by name (with its `off_virtual_file` value),
  counted, and reported as `unsupported-skipped` in the totals. The run continues — one
  undecodable app-config file never stops a multi-million-file restore.
- **Name safety**: the source NAS is Linux and happily stores names Windows cannot (`|`, `?`,
  control characters — the real archive has a `Clue Crew? ... (01|15|2020).mp4`). Every path
  segment is percent-escaped deterministically (`|` → `%7C`, `?` → `%3F`, …); clean names pass
  through byte-identical, so earlier runs' output is never renamed out from under an
  already-exists skip. Reserved device names (`CON`, `COM1`, …) and trailing dots/spaces (which
  Win32 silently strips) are escaped too. Names that still collide on a case-insensitive file
  system (`Same.txt` vs `same.txt`) get a deterministic `~<hash>` suffix and a warning naming
  both sources — counted as `COLLISION-RENAMED=n`, never a silent overwrite.
- **Path length**: Windows caps full paths at MAX_PATH (259 usable chars) unless long-path
  support is on, and caps every name component at 255 chars regardless. The run probes the
  machine's real limit once (a deep write under `.staging/`) and reports it at startup; files
  whose target exceeds it — or any single component over 255 — are warned about by name, counted
  as `too-long-skipped` / `TOO-LONG=n`, and skipped, rather than aborting a multi-hour restore
  over one deep path. Staging names are bare UUIDs: scratch space, never user-visible, always
  within every limit.
- `--self-dedup` (default on): SHA-256 of extracted content suppresses repeats across
  timestamp folders — **within a single run**. The hash set is per-run memory; it is never rebuilt
  by re-reading the output tree on a re-run (see the restart note below). `--from N --to N` scopes
  the version range; `--dry-run` counts without writing; `--verbose` logs every decision;
  `--allow-incomplete` includes versions whose status isn't "Complete".
- Writes go to a `.staging/` file (bare UUID name) first and are moved into place atomically, so an
  interrupted run never leaves half-written files.
- Restarts are idempotent and never silent: a file already in `<out>/<timestamp>/` at the same
  size counts as **already extracted** — checked before the live copy, since that is a cheap local
  stat — and is trusted **without being re-read**: a re-run costs stats, not a full re-hash or
  re-decode of the output tree. The trade-off: content identical to something an earlier run
  already extracted may be written again under the new version's folder — a duplicate copy, never
  a wrong or missing file. A startup line and a
  per-version summary — `candidates -> extracted / live-skip / selfdup-skip / already-exist`
  (plus `COLLISION-RENAMED=n` / `TOO-LONG=n` / `UNSUPPORTED=n` / `CORRUPT-SKIP=n` when non-zero) —
  print as each version finishes, so a resumed run always says what it is doing, or why it is
  writing nothing.

## Building

```
./gradlew build   # compiles and runs the tests (JUnit 5, synthetic .hbk fixtures)
./gradlew test
```

Requires a JDK 27 toolchain (Gradle resolves one; `JAVA_HOME` may point at it explicitly).

## Layout

- `src/main/java/com/brandontoner/hbjava/` — the library (see `RESUME.md` for the class map)
- `src/test/java/com/brandontoner/hbjava/SynthArchive.java` — synthetic archive builder
  (port of hbkit's `tests/synth.py`) used by the tests
- `RESUME.md` — project state, known gaps, and format pitfalls; read it before changing code

The format itself is documented in hbkit's `FORMAT.md`; this port mirrors hbkit's
`archive.py` logic and error semantics.