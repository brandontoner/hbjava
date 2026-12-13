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