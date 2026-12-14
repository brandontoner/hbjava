# RESUME — where this project stands

Read this first when starting a new chat. Last updated: 2026-12-14 (CRC-field recovery, live
snapshot trust rule, and delta-restore speed work).

## What this is

`hbjava` is a read-only Java library for Synology Hyper Backup (`.hbk`) archives — the Java
equivalent of [hbkit](https://github.com/brandontoner/hbkit) (Python). The goal is a library
that can read the format: streaming file delivery via a callback interface, byte-exact
extraction with per-chunk verification. Encryption support (Phase 2) is deliberately deferred.
On top of the library, `RestoreDeltas` is a delta-restore CLI (see below).

Reference material lives in the sibling repo `C:\Users\brand\IdeaProjects\hbkit`:

- `FORMAT.md` — the reverse-engineered format spec ([V]erified / [D]erived / [I]nferred tags).
- `src/hbkit/archive.py` — the reference reader (747 lines). The Java port mirrors its logic.
- `src/hbkit/crypto.py` — the encryption scheme (Phase 2 reference).
- `tests/synth.py` — the synthetic-archive builder (ported here as `SynthArchive.java`).
- `tests/test_hbkit.py` — ~80 behavioural tests; the port's test names mirror them.

## Status: Phase 1 core is DONE and green

`./gradlew test` → 24/24 pass (15 `HyperBackupTest` + 1 `MainTest` + 8 `RestoreDeltasTest`).
Committed through `8de07f1` (Phase 1 library); RestoreDeltas + recovery work is uncommitted —
commit when the user says so.

## RestoreDeltas (delta-restore CLI)

`src/main/java/com/brandontoner/hbjava/RestoreDeltas.java` — walks every version of an
archive and writes `<out>/<yyyy-MM-dd_HH-mm-ss>/<share>/<path>` containing only files that
(a) changed since the previous version and (b) are not byte-identical to a live copy.
Run it with `./gradlew.bat restore --args="--out DIR --live homes/brandon=Z:\ archive.hbk"`
(the `restore` JavaExec task; `--dry-run`, `--from/--to N`, `--verbose`, `--no-self-dedup`,
`--allow-incomplete`, `--exact-live`, `--on-corrupt fail|skip` available).

- **Changed-since-previous** = `size` or `mtime_sec` differs, or the path is new.
  `off_virtual_file` and `ctime_sec` are deliberately excluded: Hyper Backup rewrites them for
  every unchanged file whenever it regenerates the metadata index — measured on the real archive,
  449k of 1.53M files differ on `ovf` between two adjacent versions vs only 144 on size and
  ~78k on mtime, so including `ovf` flags ~40% of the tree every version. Directories are never
  extracted (created on demand).
- **Live dedup**: `--live PREFIX=DIR` maps archive path prefixes to live folders (longest
  prefix wins). Each mapped dir is snapshotted once (parallel per-file size+mtime, sidecars
  pruned); a candidate matching its live copy on `(size, mtime)` is skipped without reading a
  byte (rsync quick-check semantics), and same-size-but-different-mtime is settled by a streaming
  byte scan (`ComparatorStream`) stopping at the first mismatch. `--exact-live` scans every
  same-size candidate. Then SHA-256 self-dedup of extracted content across timestamp folders.
- **Atomic writes**: extract to `<out>/.staging/<name>.part`, commit with
  `Files.move(REPLACE_EXISTING)` only after the hash is known; timestamp folders are created
  at first commit, so fully-deduped versions leave no empty dirs. Proven in the field: a
  crashed run left 148 complete files and zero `.part` strays.
- **Version pinning**: uses the new `HyperBackup.entries(share, versionId)` overload (reads a
  specific version's DB without mutating the selected-version state).
- Known behaviour: versions with status != `Complete` are skipped (warning) unless
  `--allow-incomplete`; `Pool/file_pool` whole-file dedup entries (`ovf < 0`) are counted in
  `skippedUnsupported`; `@eaDir`/`*@SynoEAStream`/`*@SynoResource` sidecars pruned via `Fs.isSidecar`.

## Real-archive facts (brandon-nas_1.hbk, E:\brandontoner-backup\)

- **258 versions** (2024-12-08 → 2026-11-20); version id **65 is `Failure`** (skipped by
  default). Per-share DBs exist for 257 versions (ids 50/200/400 absent from share DBs —
  artifact of probing, not missing).
- Shares: `@AppConfig` (2 rows), `docker` (4 rows), `homes` (**1,722,160 rows** at v692:
  881,141 dirs + 841,019 files, 30,795 sidecars). `homes` id 1 = 86,843 rows. Steady-state
  change rate ≈ 14.6k files/day.
- **`Z:\` (\\Brandon-win-nas\d) = archive `homes/brandon`**, not the share root — confirmed by
  matching top-level children (`Videos`, `Documents`, `backup`, `mini`, …) and shared files
  (`Die Hard (1988).4k.mkv`). `Y:\` = `\\Brandon-win-nas\e`. `Z:\homes` does not exist.
- Largest files: `Harry Potter and the Chamber of Secrets (2002).mkv` 89.6 GB,
  `Hackers (1995).mkv` 74.7 GB, `Die Hard (1988).4k.mkv` 62.1 GB.
- `Main --list` works on it (unencrypted; RESUME gap #2 "real-archive verification" is
  partially closed — listing verified, extraction verified via RestoreDeltas spot runs).
- Heavy operations are slow: `du` on `Pool/` and Python cross-version SQL diffs both time
  out (>300 s / >600 s). Do analysis in Java or via targeted SQLite queries.
- **Real corruption confirmed (2026-12-14).** Bucket 210517 (`Pool/0/102/1621.index.2` /
  `1621.bucket.2`) has a torn/incomplete tail write. Of its 6,366 index records, 121 have a bad
  CRC32: record **6245** lost only the *last byte* of its stored CRC (the 28-byte prefix is intact;
  the payload LZ4-decodes and its MD5 matches → recoverable), and records **6246–6365** (the entire
  tail) are all zero (pre-allocated padding, unreferenced). `ChunkReader.readChunk` now attempts
  MD5 verification even when the index CRC fails, so a CRC-bad-but-MD5-valid chunk is **recovered**
  (counted in `HyperBackup.recoveredChunks()`, reported in the restore summary as
  `recovered N chunk(s)`) instead of failing. Only chunks whose MD5 *also* fails are corrupt;
  `--on-corrupt fail|skip` controls whether the run aborts (default, with a stack trace naming the
  version + file) or logs and continues. A CRC-bad record with a *garbage* prefix is rejected by a
  bounds guard (`off + clen` must fit the bucket file, `ulen` ≤ 256 MiB) before any allocation, so
  recovery can't be talked into an OOM. Regression: `HyperBackupTest`.

### Public API (`com.brandontoner.hbjava`)

- `HyperBackup.open(Path)` — accepts the `.hbk` dir, a `.bkpi` file inside it, or a parent dir.
  Throws `NeedPasswordException` for encrypted archives (no crypto yet).
- `versions()`, `shares()`, `shareVersions(share)`, `taskConfig()`, `isEncrypted()`
  (static + instance), `root()`.
- `selectVersion(int)` / `selectVersion(String)` (`"@YYYY-MM-DD[ HH:MM[:SS]]"` supported) /
  overloads with `allowIncomplete`. Default = newest complete version.
- `entries(share)` — flat pre-order list; `walk(ArchiveVisitor)` — per-entry callback
  (`visitShare` / `visitDirectory` / `visitFile`); `extract(entry, out[, verify])` and
  `readBytes(entry)` — the visitor pulls bytes itself.
- `Closeable` throughout; exceptions all extend `HbkException extends IOException`
  (`UnsupportedArchive`, `NeedPassword`, `VersionNotFound`, `InvalidVersionSpec`, `CorruptData`).

### Class map (main sources)

| class | role |
|---|---|
| `HyperBackup` | facade: open, versions, shares, walk, extract; layout discovery |
| `ChunkReader` | the read chain: virtual_file → file_chunk → chunk_index → bucket index → bucket payload; LRU bucket cache; CRC32 + MD5 verification; MD5-fallback recovery of CRC-field-damaged chunks |
| `ShardFamily` | `<N>.idx[.gen]` shard dirs concatenated into one logical stream; 64-byte header on shard 0; records start at offset 64; gap-safe reads |
| `Codecs` | LZ4 block / zlib / stored decoding, MD5-verified; candidate order mirrors hbkit |
| `EntryTree` | per-version `Config/@Share/<share>/<vid>.db` tree reader (`version_list`, `name_id_v2`/`pname_id_v2`); sidecar pruning; `NameDecryptor` hook for Phase 2 |
| `Fs` | generation resolution, AppleDouble/sidecar filters, archive detection, `SHARD_SIZE` |
| `TaskConfig` | `_Syno_TaskConfig[.gen]` parser |
| `Sql` | SQLite open via `file:` URI with `immutable=1` (no sidecars, no locks) |
| `CryptoProvider` | Phase-2 SPI — interface only, no implementation yet |
| `ArchiveEntry`, `ArchiveVisitor`, `BackupVersion` | value types + callback |

### Test fixtures

`SynthArchive.java` (test source) is a faithful port of `hbkit/tests/synth.py`: version ids
start at 1, bucket id = 0-based version index, chunk keys are content-addressed across versions
(so newer versions point back at older buckets — exercises dedup), every shard family is a
single `0.idx` with the real 64-byte header. `HyperBackupTest` ports hbkit's behavioural
checks: byte-exact round trips, walk order, zero-byte files, sidecar pruning, multi-share,
version selection (ids, `@date`, incomplete refusal, fallback without `version_info.db`),
generation suffixes, shard gaps (hbkit issue #1), corruption detection, encryption rejection,
missing-archive errors, `parseMoment` intervals.

## Known gaps / next steps (in rough priority order)

1. **Phase 2: client-side encryption.** Scheme is fully documented in `hbkit/src/hbkit/crypto.py`
   and `FORMAT.md` §7: Argon2i-derived task key, libsodium sealed boxes (`vkey.db`), per-version
   AES-256-CBC data keys, LZ4-wrapped ciphertext, filename decryption via
   `fnkey = SHA256(priv || unikey)` / `fniv = MD5(unikey || FILENAME_IV_SALT)`. The SPI
   (`CryptoProvider.decryptChunk`, `decryptName`) and the `NameDecryptor` hook in `EntryTree`
   are already in place. Needs: Argon2 + X25519/XSalsa20-Poly1305 (Bouncy Castle or libsodium
   binding), `Pool/vkey.db` reader, wrong-password check against `Config/public.pem` before
   reading data.
2. **Real-archive verification.** Everything is tested against synthetic archives only. When the
   user has a real `.hbk` (or points at one), run `Main --list` / `--extract` against it and
   compare with `hbkit`'s output. hbkit's own `test_real_archive_*` tests are skipped locally.
3. **`Pool/file_pool` whole-file dedup** — raises/throws "not supported" (same as hbkit).
   Format is tagged [?] in FORMAT.md; needs an archive that uses it to reverse.
4. **`complete_list.db`** — hbkit ignores it for reads (status comes from `version_info.db`);
   the port does too. Only needed if we later want per-version completeness checks.
5. **`on_bytes` callback** — hbkit's `extract` supports a progress callback; the port writes
   straight to the OutputStream. Add when a CLI/UI needs progress.
6. **hbkit's `--locked` mode** — encrypted archives can still be *listed* without a password
   (metadata is unencrypted). The port rejects at open time. Add `openLocked` if needed.
7. **Multi-shard `file_chunk<N>.index`** — discovery handles N directories; only N=1 is
   exercised by fixtures (real archives show 1..4).
8. **16-byte `chunk_index` records** — handled in `ChunkReader.resolveChunk` (hbkit path),
   but untested; old archives only.

## Pitfalls discovered the hard way (don't re-derive these)

- **The `file_chunk` pointer i64 is NOT written into the stream.** `synth.py` computes
  `ptr = (1 << 48) | (64 + len(fc))` *after* the 12-byte per-file header and *before* the keys,
  so the pointer only lives in the `virtual_file` record and points straight at the first key.
  An earlier fixture draft wrote the ptr into the stream and the reader then read the pointer
  as a chunk key. (hbkit `archive.py` line ~130.)
- **`Pool/chunk_index/` is directly under `Pool/`**, not under the numbered pool dir
  (`Pool/<n>/`). Bucket dirs ARE under the numbered pool dir: `Pool/<min>/<bid >> 11>/<bid & 0x7FF>/`.
- **Bucket header record size is word `w4` = byte offset 16**, not offset 4 (`getInt(4)` reads
  the *kind* word). Header words: magic @0, kind @4, variant @8, – @12, recsize @16, total @20/24.
  Record sizes: bucket index 28 or 32 (32 has CRC32 of `record[0:28]`), virtual_file 56,
  chunk_index 29 (or 16 on old archives).
- **Verification semantics**: with `verify=true` a decoded candidate is accepted ONLY when its
  MD5 matches (hbkit: `if not verify or md5 == md5`); with `verify=false` the first decodable
  candidate wins. An earlier draft had this inverted (`verify || md5Matches`) and silently
  accepted corrupted data that decoded to the right length.
- **A bad bucket-index CRC32 ≠ a lost chunk.** The CRC (bytes 28..31) covers only the 28-byte
  metadata prefix, NOT the payload — the MD5 over the decoded bytes is the authoritative integrity
  check. Confirmed in the field: a torn write zeroed just the last CRC byte while the payload
  stayed intact and MD5-valid. `ChunkReader.readChunk` therefore attempts MD5 verification even
  when the CRC fails and *recovers* such chunks (counted via `HyperBackup.recoveredChunks()`)
  instead of throwing. Recovery is bounds-guarded (`off + clen` must fit the bucket file,
  `ulen` ≤ 256 MiB) so a garbage prefix can't drive an OOM allocation. Don't "simplify" this back
  to CRC-only — it would turn recoverable corruption into hard failures.
- **`Arrays.equals(a, aFrom, aTo, b, bFrom, bTo)` ranges are independent half-open spans** —
  RestoreDeltas' live comparator first shipped as `(buf, 0, got, b, off, got)`, reusing `got`
  as the END of both spans. That only works while `off == 0` (files < 64 KiB, one loop
  iteration); once `off` advances past 64 KiB it threw
  `IllegalArgumentException: fromIndex(65536) > toIndex(5443)` — on exactly the files we want
  to skip (large, live-identical). Correct: `(buf, 0, got, b, off, off + got)`. Regression:
  `RestoreDeltasTest.largeFilesAreComparedAcrossBufferBoundaries`.
- **`Character.isDigit` is not ASCII-only** — version selectors must check `c < 128` too
  (hbkit: `text.isascii() and text.isdigit()`).
- **lz4 coordinates**: use `at.yawk.lz4:lz4-java:1.16.0`. `org.lz4:lz4-java:1.8.1` publishes a
  POM but no jar, and both declare the same Gradle capability → resolution failure. The comment
  in `build.gradle.kts` says this; don't "fix" it back.
- **LZ4 API**: decompression via `LZ4Factory.fastestInstance().safeDecompressor()`
  (`LZ4SafeDecompressor.decompress(src, srcOff, srcLen, dst, dstOff, dstLen)`); compression
  (fixtures only) via `fastCompressor()` — there is no `compressor()` method.
- **SQLite**: `jdbc:sqlite:file:///C:/...?immutable=1` (three slashes; extra leading slash only
  for absolute Unix paths). Immutable = no journal/WAL sidecars, no locks; the file is the
  source of truth. Fallback to plain read-only if the URI form is rejected.
- **`UnaryOperator<String>` can't carry a checked `IOException`** — that's why `EntryTree` has
  its own `NameDecryptor` functional interface (Phase 2 filename decryption needs it).
- **`LocalTime.of`/`LocalDate.of` throw `DateTimeException`**, not `DateTimeParseException` —
  `parseMoment` catches the former (plus the regex miss for non-dates).
- **Git Bash on Windows**: run Gradle as `./gradlew.bat` with
  `export JAVA_HOME="C:\Users\brand\.jdks\openjdk-27.0.1.1"`; `java`/`gradle` are not on PATH.
  Native tools need `C:/...`-style paths, not `/c/...`.

## Format quick reference

See `hbkit/FORMAT.md` for the full spec. The read chain in one paragraph: `virtual_file` 56-byte
record → `i64 @0 = (file_chunk_id << 48) | byte_offset` → `Config/file_chunk<id>.index` flat BE
i64 keys → each key = offset into `Pool/chunk_index` (29-byte records; `u8 mode @0`, `mode & 1`
= indirect cite → recurse; else `i32 bucket_id @1`, `i32 bucket_index_offset @5`) →
`Pool/<pool>/<bid >> 11>/<bid & 0x7FF>.index` @ offset (32-byte record: `u32 comp_len`,
`u32 offset`, `u32 uncomp_len`, `md5[16]` of decompressed, `u32 crc32` of `record[0:28]`) →
`.bucket` @ offset, `comp_len` bytes → LZ4 block (zlib fallback; type 0 = stored).
All integers big-endian. Generation suffixes `.n` resolve to the highest. Index shards are 8 MiB
concatenated; records may straddle shard boundaries; only shard 0 has the 64-byte header.