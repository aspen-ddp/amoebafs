## Project Overview

AmoebaFS is a distributed POSIX file system built on Aspen and exported over NFSv4.1 through dCache's nfs4j library. It is
written in Scala 3. `README.md` describes it for users, directory settings included.

## Aspen
- Aspen is a library here: `sbt publishLocal` in an Aspen checkout (normally `../aspen`) publishes its classes and its test
  fixtures. **Rerun it after every Aspen change**, or this repository keeps building against the old jars
- This is an ordinary user of Aspen, with no special access to its internals. If something needed is `private[aspen]`, it
  has to become public API in Aspen. Do not put code in a package under `io.github.aspen_ddp.aspen`.
  `AspenBoundarySuite` enforces this, and that neither Aspen's server nor the `aspen` program is used
- Aspen's invariants apply to every transaction. Read its root `CLAUDE.md` first (the pin rule, one update per object per
  transaction, storing the pointer of every object allocated), then its `client/CLAUDE.md` and `client/tkvl/CLAUDE.md`
- Shared libraries (scaffeine, scribe, scopt, os-lib) come with Aspen, in its versions. `build.sbt` lists only what Aspen
  does not use

## Layout
Package root: `src/main/scala/io/github/aspen_ddp/amoebafs/`

| Package | Holds |
|---|---|
| (root) | The file system interfaces (`FileSystem`, `Directory`, `File`, ...), inodes and their encoding, directory settings and the gossip that spreads their changes |
| `impl/simple` | The `simple` implementation of every file type, the inode table and file content trees |
| `impl` | `StaticTypeRegistry`: every type AmoebaFS registers with Aspen |
| `nfs` | `AmoebaNFS`, the nfs4j file system, and its operation executor |
| `cmdline` | The `amoebafs` program |
| `error` | The errors the file system reports |

`docs/superpowers/specs/archive/` has the dated designs, `Backlog.txt` the open work.

## Building and Testing
- `sbt test`, or `sbt 'testOnly *TestName -- -z "test substring"'` for one test
- Tests run a whole Aspen system in memory with Aspen's fixtures (`IntegrationTestSuite`, `TestNetwork`, `LaggingStores`,
  `PinAudit`), which come from its test jar

## Development Rules
- Prefer Scala 3 "quiet mode" syntax. Braces should still be used when they clearly enhance readability
- Prefer indented if/then/else syntax. Avoid single lines e.g. "if a == 1 then value" unless it enhances readability
- Use Scaffeine for caching and os-lib for filesystem operations
- Crash-only: there is no clean shutdown process
- Persisted formats are in `src/main/protobuf/amoebafs.proto`, which must not import Aspen's `codec.proto`. Aspen values in
  them are bytes in the encodings Aspen defines. A type's UUID must never change
- Aspen's `cmdline` toolkit (`CommandLineProgram`, `ClientSession`) is a work in progress; treat it as unstable
