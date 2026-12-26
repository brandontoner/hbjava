# RESUME — where this project stands

Read this first when starting a new chat. Last updated: 2026-12-26 (RestoreDeltas
live-stat performance work **ACTIVE** — parallel prefetch + CompletableFuture refactor +
the `--stat-threads` knob + **version-level resume** (`5019fa9`) + **async per-file
processing** (`e7fcef3`) all landed; **option B cache/I-O thread-safety DONE** — positional
`FileChannel` reads (`09cd466`) + lease-based `LeaseCache` (`38f640c`), so `ChunkReader`/
`ShardFamily` are now concurrency-safe; **timestamped log lines** (`1ff7db1`) for stall
detection. 50/50 green. The run-scoped `extractLock` still serializes every `hb.extract` —
deleting it (+ a parallel stress test) is the immediate next step. See the ACTIVE section
below. Previous milestone: version-495 `295.mkv` NoSuchFileException investigation
**RESOLVED** — zeroed tail of `Config/file_chunk5.index/340.idx.731`, file fully recoverable;
hardening `8c56d3e`, shard fan-out fix `1f00518`).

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

`./gradlew test` → 50/50 pass (19 `HyperBackupTest` + 1 `MainTest` + 30 `RestoreDeltasTest`,
zero skipped). Committed through the shard fan-out fix (`ShardFamily` now walks subdirectories: families past
4095 shards fan their overflow into `<family>/<n>/`, so the old flat scan read every chunk key
≥ 4096 × 8 MiB as corrupt — the user's version-515 `short chunk_index record` cluster; verified
on the real archive, the reported file now extracts MD5-clean) and before that the
failure-observability pass (dangling `file_chunk` shard pointers are
`CorruptDataException` naming the record + raw pointer + shard ids present, so `--on-corrupt`
covers them; `processFile` wraps *any* I/O failure with version+file context; the CLI tees
stdout/stderr into `<out>/hbjava.log`; before that, `00c5706`: UUID staging names + over-long
target skip, `4b04af9`: illegal-name sanitization, `50c5b29`: re-runs trust existing output,
`10af86b`: whole-file dedup guard).

## ACTIVE: RestoreDeltas live-stat performance (2026-12-22)

Goal: cut fresh-run wall time. Profiling on the real archive showed the live `stat()`
calls (`LiveCache.state()` SMB round-trips) dominating; extraction on E: already maxes
a single thread. **User's call (2026-12-22): stat() is where extra threads pay off
most — start there.**

I/O topology (confirmed 2026-12-22): `Z:` = `\\Brandon-win-nas\d`, a **network SMB share
on a separate machine**; extraction writes to local `E:` (Storage Space). Different
devices ⇒ stat threads and extraction don't contend; more stat threads overlap for free.

### Landed (all pushed to `origin/main`; suite now 50/50 green)

| commit | what |
|---|---|
| `bb2192d` | prefetch live stats in parallel (fan `state()` onto a pool) |
| `b58c94a` | bound the prefetch with windows (`LIVE_PREFETCH_WINDOW = 8192`; a share can be 1.5M entries) |
| `41c9a4b` | `processVersion → CompletableFuture<VersionStat>`, `prefetch → CompletableFuture<Void>`; callers `join()`. Purely structural — `processFile` deliberately left `void` until it actually runs off-thread |
| `4f21391` | **chaining/pipelining**: window N+1's prefetch is kicked off before window N's join, so stats run on the pool while the main thread extracts/scans the previous window. ≤2 windows in flight; the per-window join still precedes that window's process loop, so `processFile` reads memoized stats — no racing, dedup decisions unchanged |
| `02efb96` | **`--stat-threads N` knob**: `Options.statThreads` (12th component; the three delegating ctors pass 0 = auto), `parseArgs` validates positive, `newLiveStatPool(int)` overrides the formula when > 0. New test pins identical dedup decisions vs the default-pool run |
| `5019fa9` | **version-level resume**: completed version folders recorded in `<out>/.hbjava-state/v<id>.done` (folder + options fingerprint + counts, written atomically after the version's last file commits); a re-run skips versions whose marker matches the fingerprint and whose folder is still on disk, so an interrupted restore re-walks only the incomplete tail (floor = one baseline DB read). Fingerprint = archive + `--live`/`--exact-live`/`--no-self-dedup` (range flags excluded). `--force` ignores markers; dry-run neither reads nor writes them. `Result.resumedVersions` added; `SynthArchive.V` gains per-file mtime overrides. Tests 42→46 |
| `6040d2f` | **async prep — thread-safe shared state**: `VersionAgg` counters → `AtomicInteger`/`AtomicLong`; `extractedHashes` → `ConcurrentHashMap.newKeySet()`; `resolveTargetCollision` check-then-act → atomic `putIfAbsent` claim (two concurrent case-colliding files can no longer both keep the clean name and overwrite each other). Behavior-preserving (walk still serial), 46/46 green |
| `e7fcef3` | **async per-file processing (option A)**: each candidate becomes a `runAsync` task on the fork-join common pool — the stats + skip/extract decisions (the `Files.isRegularFile` hotspot) run in parallel, while every `hb.extract` funnels through a run-scoped `extractLock` so the (then) non-thread-safe `ChunkReader` decodes on one thread only. Versions stay sequential (diff chain via `prevByShare`); the 8192-file prefetch windows are kept and `allOf().join()` bounds each window; the next window's prefetch overlaps. `IOException` wrapped in `CompletionException` per task, unwrapped at the join so `processVersion`'s contract + `run()`'s abort are unchanged. Dedup counts stay deterministic (only *which* of two identical/colliding files wins is now non-deterministic). 46/46 green |
| `09cd466` | **positional `FileChannel` reads**: `ChunkReader`/`ShardFamily` swap the seek+read `RandomAccessFile` for `FileChannel.read(buf, pos)` (4-arg `readFully` helper), so reads at different offsets are concurrent-safe — the per-bucket/per-shard seek race is gone. Behavior-identical; 46/46 green |
| `38f640c` | **lease-based thread-safe caches**: new `LeaseCache<K, V extends Closeable>` (access-order LRU; `lease(key)` pins a resource via refcount++, eviction closes only entries whose leases drained to zero — never one in use; may run temporarily over capacity if all pinned). Routes `ChunkReader.buckets` + `ShardFamily.openCache` through it; `fileChunks`/`bucketKeyIndex` → `ConcurrentHashMap`, `fileChunk()` double-checked locking; `readChunk` split into lease-wrapper + `readChunkFrom` (the decoupled boundary); `Bucket` is `Closeable`. `extract()` is now concurrency-safe. 46/46 green |
| `1ff7db1` | **timestamped log lines**: `TimestampedOutputStream` in the `--out` tee prepends `[HH:mm:ss.SSS]` to every line (console + `hbjava.log`), so a stalled run shows as a gap between lines. Stream-layer — one change covers all print sites; lines buffer and get one stamp when the newline arrives (printf chunks don't shred); a trailing partial line is emitted on `close()`. 4 new tests, 50/50 green |

Current pipeline: `run()` → serial version loop → `processVersion()` (future) → per
share: windowed prefetch (chained, ≤2 in flight) → **parallel `processFile()` tasks on the
fork-join common pool** (`runAsync` + `allOf().join()` per window), with `hb.extract` still
serialized on a run-scoped `extractLock`. That lock is no longer a correctness necessity —
`ChunkReader`/`ShardFamily` are concurrency-safe since `09cd466`+`38f640c` (positional reads +
lease caches) — but it stays because E: write throughput already saturates one thread, so
parallel decodes would add contention, not speed. Deleting it (which lets the
`identicalToLive` byte-scan's archive decode overlap the live SMB read) is the immediate next
step. `LiveCache.state()` memoizes (absent results included) and is prefetched before its
window runs, so `state()` is a pure cache-hit inside file tasks; a failed prefetch stat is
simply uncached and `processFile`'s lazy call retries it, so a prefetch hiccup can never
change a result.

Parked: `git stash@{0}` = timing instrumentation (shelved when pivoting to the CF
refactor). Pop it if per-phase timing is needed.

### Next steps (in order)

1. **Measure the stat-vs-extract balance on a real run, then tune `--stat-threads`.**
   The knob landed in `02efb96` (default 0 = auto formula `min(32, max(8, procs*2))`).
   Pipelining can't lower the stat floor — it only hides process time behind stats; if
   stats still dominate afterward, the lever is more parallelism, not overlap. The
   parked stash has instrumentation.
2. **Option B step 2 — delete the run-scoped `extractLock` + add a parallel stress test
   (the immediate next step).** Step 1 is DONE: `ChunkReader`/`ShardFamily` are now
   concurrency-safe — positional `FileChannel.read(buf, pos)` (`09cd466`) replaced seek+read,
   and the new lease-based `LeaseCache` (`38f640c`) replaced the two non-thread-safe
   access-order LRUs (a lease pins a resource so eviction can never close it mid-read;
   `ConcurrentHashMap`s for `fileChunks`/`bucketKeyIndex`) — so `extract()` is safe to call
   concurrently. What remains: `RestoreDeltas` still funnels every `hb.extract` through one
   run-scoped `extractLock` (passed `processVersion` → `processFile` → `identicalToLive`),
   which serializes the byte-scan's archive decode *and* its live SMB read under a single
   monitor — the user's profiler flagged this hold as the dominant `selfTime`. Deleting it lets
   those overlap. Caveat: a fresh restore likely won't speed up (E: write throughput is the
   ceiling); the win is closing main-thread gaps on byte-scan-heavy re-runs. **Blocker:** all
   50 tests are single-threaded and exercise none of the concurrent paths, so a parallel
   stress test must land with the lock removal. (Memory-mapped files were the user's
   alternative; not needed now.) Tuning lever carried over: file tasks run on
   `ForkJoinPool.commonPool()` (procs-1 threads, per the user's ask); a dedicated larger pool
   would pipeline more stats concurrently if stat overlap looks shallow.
3. **Optional rigor:** a multi-window test (>8192 files). The suite's archives are all
   <8192 files, so they exercise only the single-window path; correctness is robust
   regardless (lazy `state()` retry), but the overlap bookkeeping is untested.
4. **Resume follow-up (deferred from `5019fa9`):** make the prefetch output-aware so a
   version that was mid-flight when a run died stops over-statting its already-extracted
   candidates. Core resume is done; this only trims the one in-progress version's stat cost.

### Conventions that kept runs clean

- Commit message via a scratch file (apostrophes), `git commit -F "C:/Users/brand/..."`
  — native git cannot read MSYS `/c/...` paths (`$HOME` expansion breaks it).
- Stage only the source file; `.idea/gradle.xml` stays dirty (IDE noise), never commit it.
- Push after each green step; the commit chain above is the audit trail.

## RESOLVED investigation: version-495 `295.mkv` — NoSuchFileException (opened + closed 2026-12-16)

**Symptom** (user-reported during a re-run after the fan-out fix, `--on-corrupt` at its default
FAIL):

```
error: version 495, file homes/brandon/backup/mini/daily.0/localhost/home/brandon/plex/Library/Application Support/Plex Media Server/Cache/Transcode/Downloads/295/295.mkv: java.nio.file.NoSuchFileException: E:\brandontoner-backup\brandon-nas_1.hbk\Pool\0\15890
```

**Ruled out — not the staging race the user suspected.** The exception path is archive-side
(inside the `.hbk`), not the output/staging tree. Throw site: `ChunkReader.openBucket` →
`Fs.resolveGeneration` → `Files.list` on `Pool/0/<bid>>11>`. `Pool/0/15890` can never be a
valid bucket dir: the archive has only 193 bucket dirs (ids 0..192; `bucketID.counter` =
393,431), so dir 15890 ⇒ a decoded bucket id ≈ 32.5M (32,542,720–32,544,767) — garbage read
from a `chunk_index` record somewhere in this file's chain. The failure reproduces through the
library API (`readBytes` on the entry throws the same exception).

**What's known so far (Probe495, run 2026-12-16):** the chain head is healthy. vf pointer
`0x50000aa763338` → `file_chunk` shard 5, offset 2,859,873,080 (in range; family total
5,338,528,064). The first 64 chunk keys are perfectly sequential (+29 B each), every one a
direct record → bucket 360148 (dir 175/1748 EXISTS), index offsets stepping by 32. Index
families: `chunk_index` total 45,677,350,514 / 29-B records; `virtual_file` total
24,215,513,064 / 56-B records. `homes@495` has 1,559,577 entries. The target file is
1,152,506,323 B (ovf 11,538,371,888) ≈ 4,400 chunks — so the anomaly is deeper than key 64.

**RESOLVED — root cause: archive data damage, not an hbjava bug.** `295.mkv`'s chunk-key list
lives in `Config/file_chunk5.index` — a **sharded directory** (600 shard files, ids 0..636, 8 MiB
each; shard 0 is `0.idx.1125`, the rest carry per-shard generations, e.g. shard 340 = `340.idx.731`).
The vf pointer `0x50000aa763338` = `(file_chunk_id 5 << 48) | 2,859,873,080` → key list at shard
**340** @ in-shard 7,746,360; the list is 140,590 BE-i64 keys (avg chunk 8,197 B for the
1,152,506,323 B file — chunks are ~4–10 KB variable, NOT 256 KiB).

**The damage:** `Config/file_chunk5.index/340.idx.731` is full-size (8,388,608 B) but its **last
3,723 bytes are zero** (non-zero data ends at byte 8,384,885). That zeroed tail is exactly keys
[79815..80280] of this file's list (466 keys): key[79815] lost its low 3 bytes (`36 9c 10` →
`00 00 00`), so it decodes as 34,544,287,744 = 4118 × 8 MiB → garbage bid 32,543,220 →
`Pool/0/15890` → the reported NoSuchFileException. Keys [79816..80280] are fully zero. Keys
[0..79814] and [80281..140589] are intact; shard 341 resumes cleanly at offset 0. A contiguous
zeroed tail ending exactly at a shard boundary = truncated/zero-padded write or bad-sector read —
most likely a **copy artifact** in the E:\ copy (the NAS original is not ruled out without
re-checking it).

**The file is fully recoverable — verified 466/466.** The key list is contiguous (+29 B per ci
record) across the damage: every true key is `34,547,866,640 + (n−79815)×29`, and each reconstructs
to a valid ci record decoding to `(bid 360196, boff 117,056 + (n−79815)×32)` — exactly the
bucket-index slots the intact neighbours bracket as a gap (key[79814] boff 117,024 → key[80281]
boff 131,968 = 466 slots × 32 B). The Pool payload (bucket 360196) is untouched; nothing is truly
lost. (A whole-list grid walk confirmed: 300k keys scanned, only this one damaged region; keys
≥ 140,590 are past the list end, i.e. other archive data.)

### How to fix (user's call)

1. **Re-copy `Config/file_chunk5.index/340.idx.731` (or the whole archive) from the NAS** — if the
   NAS original is intact this is the cleanest fix. Do this first.
2. **Repair in place:** write the 466 reconstructed keys (3,728 B) at offset 8,384,880 of
   `340.idx.731` (back the shard up first). Values verified 466/466; the region is zero garbage
   today, so writing correct keys can only help.
3. **hbjava hardening — DONE (`8c56d3e`):** `ChunkReader.openBucket` now validates bucket
   resolution and raises a named `CorruptDataException` (skippable via `--on-corrupt skip`) when
   the bucket **directory** does not exist, or when the directory exists but its `.index` /
   `.bucket` file is missing. Previously these fell through to `Files.list` /
   `Fs.resolveGeneration` → bare `NoSuchFileException` / `HbkException`, which `processFile`
   wraps but keeps **fatal even under `--on-corrupt skip`**. Proven end-to-end by
   `RestoreDeltasTest.chunkPointingAtMissingBucketDirAbortsOrFailOrSkipsWithContext` (FAIL aborts
   naming file + bucket dir; SKIP counts the file and carries on) plus a HyperBackup-level unit
   test; 40/40 green. **Scope note:** this is the `bid >> 11` past-the-last-dir half of the idea,
   implemented as a directory-existence check — not a `bid ≥ bucketID.counter` decode-time guard.
   The counter isn't plumbed into `ChunkReader`, and `SynthArchive` writes no counter file, so the
   missing-dir check catches the same damage class (garbage bid → dir outside the archive's 0..192)
   while staying testable. A decode-time `bid ≥ counter` guard remains a possible future add.

**Probe notes:** `build/probe-src/Probe495d.java` (payload-driven walk reproducing `extract()`'s
stop + reader-identical `ByteBuffer.wrap(idx, boff, 4).getInt()` record reads) located the failing
key at index 79,815. Always run probes with `-Xmx3g` (uncapped → JVM commit-memory exhaustion,
errno 1455; the box runs `7zG`/`llama-server`). `javac`/`java` are not on PATH — use
`"$JAVA_HOME/bin/javac"`.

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
  prefix wins). The live tree is **not** walked up front: `LiveCache` stats each candidate's live
  counterpart (size + mtime) on first need and memoizes it for the run (absent results included),
  so a slow SMB drive is only touched for paths that actually come up (~78.5k candidates/version
  instead of ~1.7M stat calls). A candidate matching its live copy on `(size, mtime)` is skipped
  without reading a byte (rsync quick-check semantics), and same-size-but-different-mtime is
  settled by a streaming byte scan (`ComparatorStream`) stopping at the first mismatch.
  `--exact-live` scans every same-size candidate. Then SHA-256 self-dedup of extracted content
  across timestamp folders — within the run only; the dedup set is per-run memory, and re-runs
  trust existing output on size alone instead of re-hashing the tree (see pitfalls).
- **Atomic writes**: extract to `<out>/.staging/<uuid>.part`, commit with
  `Files.move(REPLACE_EXISTING)` only after the hash is known; timestamp folders are created
  at first commit, so fully-deduped versions leave no empty dirs. Proven in the field: a
  crashed run left 148 complete files and zero `.part` strays.
- **Name safety**: Windows-illegal characters in archive names (`|`, `?`, control chars — the
  NAS is Linux) are percent-escaped per segment, deterministically; clean names pass through
  byte-identical. Entries that still collide on a case-insensitive file system (case-only
  differences) get a `~<sha256-8>` suffix + warning, counted `COLLISION-RENAMED` (see pitfalls).
- **Path length**: the machine's effective path limit is probed once per run (a deep write under
  `.staging/`: 259 usable MAX_PATH chars, or 32000 with long-path support) and reported at
  startup. Targets over the limit — or any single name component over NTFS's absolute 255-char
  cap, which long-path support does not lift — are warned about by name, counted `TOO-LONG=n` /
  `too-long-skipped`, and skipped; the run carries on. Staging names are bare UUIDs (scratch,
  never user-visible, always within every limit) — the old flattened-path name blew past the
  255-per-component cap on a real `.gradle/caches` transforms path (267 chars flattened).
- **Failure observability**: damage-class errors (CRC mismatch, MD5 mismatch, truncated record,
  size mismatch, dangling `file_chunk` shard pointer, short `chunk_index` record — now naming
  the shard id + stream total) are all `CorruptDataException`, so
  `processFile`'s policy-aware catch sees them — FAIL aborts naming version+file, SKIP counts
  and carries on. The dangling-shard error names the `ovf`, the raw pointer it held, and the
  shard ids the archive has. Any *other* I/O failure during a file write is wrapped with
  version+file context too (stays fatal — environmental, not damage). The CLI tees
  stdout/stderr into `<out>/hbjava.log` (append; banner with exact args per run).
- **Version pinning**: uses the new `HyperBackup.entries(share, versionId)` overload (reads a
  specific version's DB without mutating the selected-version state).
- Known behaviour: versions with status != `Complete` are skipped (warning) unless
  `--allow-incomplete`; whole-file dedup entries (`ovf < 0`, content lives in `Pool/file_pool`)
  are counted in `skippedUnsupported`, warned per file (naming share/path + the `ovf` value), and
  reported in the per-version (`UNSUPPORTED=n`) and total (`unsupported-skipped`) summaries — the
  run continues rather than aborting (see gap #3 for why decoding isn't possible yet);
  `@eaDir`/`*@SynoEAStream`/`*@SynoResource` sidecars pruned via `Fs.isSidecar`.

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
- **Whole-file dedup exists in this archive (2026-12-14):** `@AppConfig/config.dss` (39,576 B,
  v677+) has `off_virtual_file = -59` — NOT the documented `-1` sentinel. `Pool/file_pool/` holds
  46 blobs + `file_pool_map.db` (46 rows). `docker` (4 rows) and `homes` (1,722,160 rows at v692)
  have zero negative-ovf rows: user data is entirely chunked, so skipping file_pool entries loses
  only Synology app config, never user files.
- **`Config/` has `file_chunk1.index` … `file_chunk8.index` — no shard 0** (verified
  2026-12-15). A real-archive restore hit `no file_chunk0.index in archive`: some entry's
  virtual_file pointer references a shard the archive never had (zeroed/damaged record, or a
  writer hbjava misreads). Which file/version is unknown until the next run — the enriched
  error now names it. `--on-corrupt skip` carries past it.
- **`Pool/chunk_index` fans out into a subdirectory (2026-12-15).** Shards 0..4095 sit flat —
  with ~68 genuinely-missing ids (gaps: 3111, 3121, 3343-3383, 3450, 3945-4038, …); shards
  4096..5445 live in `Pool/chunk_index/1/` (per-shard generations vary: `4096.idx.731`,
  `5170.idx.765`, …). Logical total = 5445 × 8 MiB + tail ≈ 45.7 GB (physical ≈ 42 GiB);
  `bucketID.counter` = 393,431. `virtual_file.index` (2048 shards) and `file_chunk1..8.index`
  (~600-674 shards each) stay flat. This — not archive damage — caused the version-515
  `CORRUPT (skipped) … short chunk_index record at 43374386448` cluster: the key → shard 5170
  (in `1/`), a valid indirect record (mode `0x01`) citing 31,258,260,282 → shard 3726 (flat).
  homes@515 has 1,558,305 entries; a 20k-file scan found 2 more affected files
  (`BRANDON-PC/Configuration/Catalog{1,2}.edb`, first key shard 5171). hbkit shares the
  blind spot (`os.listdir`, `archive.py` ~line 214) — unfixed there.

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
| `ChunkReader` | the read chain: virtual_file → file_chunk → chunk_index → bucket index → bucket payload; thread-safe (positional `FileChannel` reads + `LeaseCache` bucket LRU); CRC32 + MD5 verification; MD5-fallback recovery of CRC-field-damaged chunks |
| `ShardFamily` | `<N>.idx[.gen]` shard dirs concatenated into one logical stream; 64-byte header on shard 0; records start at offset 64; gap-safe reads; walks subdirectory fan-out (shards ≥ 4096); thread-safe via `LeaseCache` |
| `LeaseCache` | reusable thread-safe access-order LRU of `Closeable` resources; `lease(key)` pins via refcount++, eviction closes only entries whose leases drained to zero — the backbone of `ChunkReader`/`ShardFamily` concurrency safety |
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

**The version-495 investigation above is RESOLVED** (archive data damage, file recoverable), and the
optional hbjava hardening (option 3) **landed in `8c56d3e`** — a chunk record pointing at a missing
bucket dir is now a named, `--on-corrupt skip`-able `CorruptDataException` instead of a fatal bare
`NoSuchFileException`. The user is wiping and re-running the backup, so the re-copy / in-place-repair
options are moot for this archive. The items below are the backlog — the active
performance work (live-stat parallelism) is tracked in its own ACTIVE section above.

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
3. **`Pool/file_pool` whole-file dedup** — RestoreDeltas now skips these with a per-file warning +
   `skippedUnsupported` count (the run no longer aborts); `ChunkReader.extract` still throws as a
   backstop, now naming the `ovf` value. The format remains undecoded. Real-archive reverse
   engineering (probes 11–19, 2026-12-14) found: blobs are `<id>.file.<gen>` files named by
   `file_pool_map.db` ids (46 rows, refcounts 1–37; `off_virtual_file = -N` ↔ map id N;
   `file_id.counter` is a BE u64 = 60). Each blob: magic `e2 35 ab c8` (LE `0xC8AB35E2` — appears
   in no other HB structure), ~0x138 mostly-zero bytes, per-file fields at 0x13C/0x144/0x148,
   then at 0x14C a `f0 ff ff ff` marker (the same marker starts the unclassified high-entropy
   region after bucket 210517's torn tail — possibly the same construct) + variable `ff` padding,
   an XZ magic (`fd 37 7a 58 5a 00`) at a variable offset (~366–411), then a header region
   **identical across all 46 blobs** except a 6-byte per-file field, then a high-entropy payload,
   then a size-class-dependent 8-byte group + a constant 12-byte tail (`b1 c4 67 fb 02 00 00 00
   00 04 59 5a`). The XZ magic is a decoy: the stream header after it is invalid (check byte
   `e6`), the payload is not plain XZ/LZ4/raw, and the original size (39,576) appears nowhere in
   the blob. The constant-across-all-blobs header suggests a fixed, possibly encrypted/obfuscated
   container; the most complete public RE (woutervanranst/synology-hyperbackup-reverse-engineering,
   locally cached at `%LOCALAPPDATA%\hermes\cache\web\github.com-e69f4bdfa2.md`) also only
   "partially decoded" this format and could not restore its own config.dss sample. Impact is
   small: only Synology app-config files (`@AppConfig/config.dss`, 1 of 2 rows; `docker` and
   `homes` have zero negative-ovf rows — user data is entirely chunked). Decoding would need the
   container key (likely embedded in the HB binary) — parked unless the user wants to pursue it.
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
- **A bare `HbkException` escapes `processFile`'s context-aware catch.** The corrupt catch only
  sees `CorruptDataException`; anything thrown as plain `HbkException` (the old dangling-shard
  error was one) sails past to `main()` with no version/file context — the user sees
  `error: no file_chunk0.index in archive` and nothing else. Damage-class errors must be
  `CorruptDataException`; non-damage I/O errors get an explicit context-wrapping catch in
  `processFile`. Same lesson: log the record, not just the symptom.
- **Index families fan out into subdirectories past 4095 shards — never assume flat.** Real
  example (user-reported, 2026-12-15): `Pool/chunk_index/1/` holds shards 4096..5445 while
  0..4095 stay flat; `ShardFamily`'s `Files.list` scan never saw them, so every chunk key
  ≥ 4096 × 8 MiB read as past the stream end → `short chunk_index record` → healthy official
  backups reported CORRUPT in bulk (the user's suspicion of an hbjava bug was right; FORMAT.md
  and hbkit don't document the fan-out either). Fix: walk the tree at any depth; a shard's
  logical offset is always `id * SHARD_SIZE` wherever its file lives (gap-preserving mapping
  re-confirmed: the dense-concatenation alternative puts the same key at shard 5238, whose
  bytes are garbage). Same id at the same generation in two places = ambiguous → throw.
  Regressions: `HyperBackupTest.shardsInSubdirectoriesArePartOfTheFamily`,
  `sameShardAtSameGenerationInTwoPlacesFails`.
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
- **`off_virtual_file = -1` is NOT the only whole-file-dedup sentinel.** hbkit/FORMAT.md document
  `-1`, but the real archive's `config.dss` has `-59` (↔ `file_pool_map` id 59). Guard on
  `ovf < 0`, never `== -1`: the old guard let `-59` through to `ChunkReader`, whose throw aborted
  the whole restore mid-run with no file attribution. Regression:
  `RestoreDeltasTest.wholeFileDedupEntriesAreSkippedNotFatal`.
- **Probe output gets pruned by the harness** — long-running Python probes on `E:\` (slow) must
  redirect to a file (`python3 probeN.py > out.txt`) and grep it, or print incrementally with
  `flush=True`; several rounds of results were lost to truncation/timeout before that lesson stuck.
- **Don't re-seed self-dedup by re-reading the output tree.** Re-running the restore used to hash
  every already-extracted file (to rebuild the SHA-256 dedup set so a restart dedups like an
  uninterrupted run); that full re-read of the output dominated re-run time (user-reported,
  2026-12-14). Removed: existing output is trusted on size alone (same policy as live copies),
  the dedup set is per-run memory. The only consequence is benign — content identical to an
  earlier run's output may be written again under a new version's folder (duplicate copy, never a
  wrong/missing file; the set can only shrink, so it can never cause a false skip). If duplicates
  ever matter, persist a hash manifest (append on commit, stat-verify on load) — do NOT resurrect
  the rescan. Regression: `RestoreDeltasTest.restartTrustsExistingOutputWithoutRescanning`.
- **The NAS stores Windows-illegal file names; `Path.resolve` throws on them.** Real example:
  `Clue Crew? Nancy Drew? Shadow At Water's Edge (01|15|2020).mp4` killed a run with
  `InvalidPathException: Illegal char <|>` (user-reported, 2026-12-14). `RestoreDeltas` now
  percent-escapes `<>:"\|?*` + control chars per segment (`sanitizeSegment`), deterministically;
  `%` is escaped only in dirty segments so clean names (and earlier runs' output) stay
  byte-identical; reserved device names and trailing dots/spaces (Win32 strips them silently) are
  escaped too. Sanitization alone is NOT enough for the user's bijection requirement:
  case-insensitive file systems still collapse `Same.txt`/`same.txt`, so a per-run owner map
  renames the loser to `~<sha256-8>` and warns (counted `COLLISION-RENAMED`). Don't "simplify"
  to a naive replace-to-`_` scheme — that is not injective (`a?b` and `a|b` would collide).
  Regressions: `RestoreDeltasTest.sanitizeSegmentEscapesWindowsIllegalNames`,
  `extractsWindowsIllegalNamesSanitized`, `caseCollisionsAreRenamedNotOverwritten`.
- **Windows path length kills deep archive paths twice over.** Real example (user-reported,
  2026-12-14): a `.gradle/caches/8.10/transforms/...` file flattened into a 267-char staging
  name blew past NTFS's absolute 255-char per-component cap — `FileSystemException: ... filename,
  directory name, or volume label syntax is incorrect` from `Files.newOutputStream`; the full
  target path was ~310 chars, past MAX_PATH too. Two fixes: staging names are bare UUIDs (scratch,
  never user-visible — the old flattened-path naming was the only reason they could get long);
  and `processFile` gates every target through `pathLimitProblem` (component > 255, or total > the
  machine's probed limit) BEFORE any write — warn by name, count `TOO-LONG=n`, skip, carry on,
  same policy as `ovf < 0` and corrupt skips. The machine's limit is probed once per run
  (`probePathLimit`: a real deep write under `.staging/`, because java.exe's manifest is not ours
  to edit — LongPathsEnabled alone is not enough, the app must be `longPathAware` too); 259 if
  unsupported, 32000 if supported. The per-component cap holds even WITH long-path support —
  don't gate only on total length. Regressions:
  `RestoreDeltasTest.pathLimitProblemFlagsOverlongTargets` (read lengths back from built paths —
  hand-computed segment lengths burned this test twice),
  `skipsFilesWhoseTargetPathExceedsWindowsLimits`.
- **Stream-layer line stamping must buffer until the newline — never stamp on `flush()`.**
  `TimestampedOutputStream` (`1ff7db1`) prepends `[HH:mm:ss.SSS]` per line. The first cut
  emitted a stamp on every `flush()` — but `printf`/`Formatter` writes a line in chunks with
  flushes between them, so formatted lines got shredded with one stamp per chunk. Fix: buffer
  the line and emit `stamp + line` once when the newline arrives; `flush()` only flushes the
  underlying sink; a trailing partial line is emitted on `close()`. Related test gotcha: the
  Windows log uses CRLF, so a test that splits on a bare newline leaves a trailing carriage
  return that a `.*` regex won't match — split on the CR-optional-newline pattern instead.
  Regression: `RestoreDeltasTest.timestampedOutputStreamStampsMultiChunkLineOnce` +
  `mainTeesTimestampedLinesIntoLogFile`.

## Format quick reference

See `hbkit/FORMAT.md` for the full spec. The read chain in one paragraph: `virtual_file` 56-byte
record → `i64 @0 = (file_chunk_id << 48) | byte_offset` → `Config/file_chunk<id>.index` flat BE
i64 keys → each key = offset into `Pool/chunk_index` (29-byte records; `u8 mode @0`, `mode & 1`
= indirect cite → recurse; else `i32 bucket_id @1`, `i32 bucket_index_offset @5`) →
`Pool/<pool>/<bid >> 11>/<bid & 0x7FF>.index` @ offset (32-byte record: `u32 comp_len`,
`u32 offset`, `u32 uncomp_len`, `md5[16]` of decompressed, `u32 crc32` of `record[0:28]`) →
`.bucket` @ offset, `comp_len` bytes → LZ4 block (zlib fallback; type 0 = stored).
All integers big-endian. Generation suffixes `.n` resolve to the highest. Index shards are 8 MiB
concatenated (a shard's logical offset is `id × 8 MiB`; families past 4095 shards fan overflow
into subdirectories, e.g. `chunk_index/1/`); records may straddle shard boundaries; only shard 0
has the 64-byte header.