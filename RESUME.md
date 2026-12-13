# RESUME — where this project stands

Read this first when starting a new chat. Last updated: 2026-12-13.

## What this is

`hbjava` is a read-only Java library for Synology Hyper Backup (`.hbk`) archives — the Java
equivalent of [hbkit](https://github.com/brandontoner/hbkit) (Python). The goal is a library
that can read the format: streaming file delivery via a callback interface, byte-exact
extraction with per-chunk verification. Encryption support (Phase 2) is deliberately deferred.

Reference material lives in the sibling repo `C:\Users\brand\IdeaProjects\hbkit`:

- `FORMAT.md` — the reverse-engineered format spec ([V]erified / [D]erived / [I]nferred tags).
- `src/hbkit/archive.py` — the reference reader (747 lines). The Java port mirrors its logic.
- `src/hbkit/crypto.py` — the encryption scheme (Phase 2 reference).
- `tests/synth.py` — the synthetic-archive builder (ported here as `SynthArchive.java`).
- `tests/test_hbkit.py` — ~80 behavioural tests; the port's test names mirror them.

## Status: Phase 1 core is DONE and green

`./gradlew test` → 15/15 pass (14 `HyperBackupTest` + 1 `MainTest`). Nothing is committed to
git yet beyond the original scaffold — commit when the user says so.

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
| `ChunkReader` | the read chain: virtual_file → file_chunk → chunk_index → bucket index → bucket payload; LRU bucket cache; CRC32 + MD5 verification |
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