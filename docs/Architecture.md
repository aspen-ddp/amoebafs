# AmoebaFS Architecture

This document describes how AmoebaFS is designed and why, and where to find things in the code. The
[README](../README.md) covers what it can do and how to run it.

AmoebaFS is a library user of [Aspen](https://github.com/aspen-ddp/aspen), which provides the distributed
storage, transactions and failure recovery. What remains for AmoebaFS is to represent a POSIX file system as
Aspen objects and to keep every change of it atomic. Aspen's
[Architecture](https://github.com/aspen-ddp/aspen/blob/main/docs/Architecture.md) document is recommended
reading. These are the concepts used most here:

| Aspen concept | What to know |
|---|---|
| Object | A DataObject holds a blob, a KeyValueObject holds key/value pairs. Found only through its ObjectPointer, which must be stored in some other object. Deleted when its reference count becomes zero |
| Revision | Changes with every update of an object, and names the transaction that made it |
| Transaction | Changes any number of objects atomically, each at most once, if all of its requirements hold. A typical one is that an object is still at the revision it was read at. If not, the transaction aborts and the caller tries again |
| Storage pool, allocation group | Where objects are allocated from, through an ObjectAllocator. A pool decides the media, the location and the IDA: the replication or erasure coding used |
| TKVL | Tiered Key Value List, a distributed B-Tree-like structure. Its root is stored in an object of the application's choice, through a RootManager |
| Durable task | Work recorded in an object, so that it is resumed after a crash |

## Overview

```mermaid
flowchart TD
    client[NFSv4.1 clients] --> nfs4j["nfs4j: protocol, sessions, locks, permission checks"]
    nfs4j --> nfs["nfs.AmoebaNFS: maps NFS operations to the file system"]
    nfs --> api["FileSystem, Directory, File: the file system interfaces"]
    api --> simple["impl.simple: the implementation of every file type"]
    simple --> aspen["AspenClient: transactions, reads, TKVLs, durable tasks"]
    aspen --> stores[Aspen hosts and storage pools]
```

An `amoebafs serve` process contains everything from nfs4j down to the Aspen client. It stores nothing itself,
so servers can be added, killed and restarted freely. Several may serve the same filesystem. They coordinate
through Aspen's transactions rather than by talking to each other, with one exception: a gossip message that
only speeds up the spread of changed directory settings.

## Key design decisions

| Decision | Reason |
|---|---|
| [One transaction per namespace change](#one-transaction-per-change) | No journal, no fsck, no partial states to recover from |
| [Every content change also writes the inode](#the-inode-is-the-point-of-truth) | One revision tells whether anything about a file or directory has changed. Caching and NFS change detection depend on it |
| [Operations on a file queue within a server](#operations-queue-within-a-server) | As each change writes the inode, concurrent ones would abort each other |
| [Servers may briefly see each other's changes late](#several-servers) | Reads never wait for undecided transactions. Stored data is protected by requirements instead |
| [Content is freed by durable tasks](#deletion) | Deleting a huge file takes one small transaction, and the space is freed even if the server dies |
| [Allocators are chosen when something is created](#directory-settings) | Data is placed by media and region, without any lookup of placement when it is read |
| [The implementation is named in each inode](#pluggable-implementations) | New file and directory designs can be added beside the existing ones |

## Stored layout

```mermaid
flowchart TD
    registry["Aspen registry: filesystem name"] --> root["Filesystem root object"]
    root --> table["Inode table (TKVL)<br/>inode number → inode pointer"]
    root --> tasks["Durable task executor"]
    table --> dir["Directory inode"]
    table --> file["File inode"]
    dir --> dtree["Directory tree (TKVL)<br/>name → inode pointer"]
    dtree --> file
    file --> ftree["Index tree (TKVL)<br/>file offset → segment pointer"]
    ftree --> seg["Segments (DataObjects)"]
```

| Structure | Allocated from |
|---|---|
| Root object, inode table, tasks | The filesystem's allocator, given to `amoebafs create` |
| Inodes | The inode allocator of the directory they are created in |
| Directory trees and file index trees | The directory allocator, likewise |
| Segments | The data allocator, likewise |

### Inodes

An inode is a DataObject containing the `Inode` message of `amoebafs.proto`: the POSIX attributes, the UUID of
the implementation, and content that depends on the file type. A symlink's target and a device's number are in
the inode itself. Files and directories hold the root of their tree. A tree has no nodes until its first
entry, so an empty file or directory is just an inode.

Persisted formats are AmoebaFS's own. Aspen values within them, such as object pointers, are opaque bytes in
the encoding Aspen defines.

### Inode pointers and the inode table

Directory entries hold an `InodePointer`: the file type, the inode number and the ObjectPointer. A path lookup
therefore goes straight from an entry to the inode, and never reads the inode table.

The table exists because NFS file handles contain only the inode number. Even then it is rarely needed, as
`FileSystem` remembers the pointers it has recently seen.

Inode numbers are allocated without a central counter. Each server starts at a random 64-bit number, counts up
from it, and jumps to a new random position whenever a transaction fails. The insert requires that the number
is unused. Servers thus normally work in different parts of the table and do not collide.

### Directories

A directory's tree is ordered by a hash of the entry name, not by the name itself (`DirectoryKey`). The reason
is READDIR: NFS clients list a directory in pieces, and resume from a 64-bit cookie. As the cookie is derived
from the name's hash, it stays valid while entries come and go, and a listing resumes by seeking to it in the
tree.

A directory's inode also holds a pointer to its parent and its settings. Its link count is always 1, as
subdirectories are not counted.

### File content

Content is divided into segments of 4 MiB, or less if the data allocator's objects must be smaller. The size
is recorded in the inode and fixed for the file's life. Missing and short segments read as zeros, which is how
sparse files work and why extending a file changes only its size.

I/O depends on the IDA of the data allocator (`SimpleFileContent`):

* **Replication and RandomAccessReedSolomon** support ranged I/O. Reads fetch pages of 128 KiB, appends send
  only the new bytes, and overwrites first read only the bytes they replace, which are needed to compute the
  change of the parity
* **ReedSolomon** does not. Whole segments are read and written

All segments of a file must have one IDA, so a data allocator is either a pool or a group with a fixed IDA.

## Changes

### One transaction per change

All objects a change involves are updated in a single Aspen transaction. Creating a file, for example,
allocates the inode, adds it to the inode table, inserts the directory entry and updates the directory's
times. Either all of it happens or none. A rename onto an existing name also unlinks the file it replaces, and
moving a directory updates its parent pointer.

Methods named `prepare...` add their part to the caller's transaction (`using tx: Transaction`) without
committing it. This is how operations are composed. `Directory` pairs most of them with a method that runs the
whole operation, such as `prepareRename` and `rename`.

Correctness under concurrency comes from the requirements, never from what was read beforehand. Some that
matter:

* A new entry requires that the name is still absent, and a removed or replaced one that it is still at the
  revision read
* Removing a directory requires that it is still empty
* Moving a directory requires that all ancestors of the destination are unchanged, so two concurrent moves
  cannot create a circle

A write is split at segment boundaries, with one transaction for each segment. A large write is therefore not
atomic as a whole, but the file's size and times always match the content that has been written.

### The inode is the point of truth

Every change of a file's content or a directory's entries writes the inode in the same transaction. This costs
an additional object per transaction but provides three things:

* The inode's revision tells whether anything has changed. A server that re-reads the inode and finds an
  unexpected revision drops what it has cached of the content
* It provides the change attribute by which NFS clients validate their own caches
* Stores apply only committed transactions, so reading the inode at a revision proves that its transaction
  committed. Reads of the content that follow then wait for that transaction to be applied
  (`FileSystem.readInode`). They do so even if the content is in a different pool

### Operations queue within a server

As changes of one inode collide, a server runs them one at a time. `FileSystem` keeps at most one live object
for each inode, shared by everything that uses it, and `SimpleBaseFile` queues the operations on it.
`Directory.inTurn` does the same for changes of a directory's entries. Operations that change a file's link
count take a turn in that file's queue as well.

Collisions with other servers remain possible. The attempt then aborts, the inode is read again and the
operation is retried.

Errors are either permanent or worth retrying, and the distinction matters: retrying a permanent failure
forever would block every operation queued behind it. See `SimpleBaseFile.refreshForRetry` and
`Directory.isPermanent`. A commit can also end with an unknown outcome. The retry must then recognize that its
earlier attempt succeeded, which is the purpose of `made` in `Directory.retrying`.

### Writes and durability

Each file has one `FileHandle` per server, shared by all of its users. It queues writes, merges adjacent ones
and applies them in order. A write returns immediately while less than 1 MiB is queued, and otherwise waits.
Truncates go through the same queue.

This maps onto the NFS model. `UNSTABLE` writes may remain in the queue, and `COMMIT` waits until they are
durable. Accepted writes are visible to this server's readers at once, in both content and attributes, even
though they are not stored yet. If a write fails, the handle fails permanently and the error is reported to
the next `COMMIT`. `EvictedFlushes` ensures this also holds for handles that have left the cache, as a lost
error would mean silently lost data.

The change attribute of a regular file is a `version` in the inode rather than its revision. A client must see
it change when a write is accepted, but not again when that write is applied, or it would mistake its own
write for someone else's. Each change is therefore given a random step when it is accepted, which is added to
the version when it is applied (`ContentChange`).

### Deletion

Removing the last link deletes the inode and its entry in the inode table. The same transaction enrolls a
durable task that holds the root of the content tree. The task then deletes the segments and the tree in the
background. Truncation is similar: the part of the index tree past the new end is split off in the transaction
and handed to a task.

Every server looks periodically for tasks that have been left behind by one that died, and takes them over.
Two servers may thus run the same task, and the tasks are written to allow it.

Files are deleted immediately, even if a client has them open. NFS clients handle this themselves by renaming
such files instead of removing them.

## Caching

| Cache | Holds | Kept correct by |
|---|---|---|
| `FileSystem.files` | The live object of each inode in use | Refreshed on each load |
| `FileSystem.seenPointers` | Inode number to pointer | An inode that cannot be read is looked up in the table again |
| `ContentCache` | File content in pages, shared by all files. An eighth of the heap, up to 512 MiB | Dropped when the inode changed unexpectedly |
| `ContentTrees` and Aspen's `TierCache` | Upper tiers of trees | Outdated ones cost only extra reads, except after a truncate by another server |
| `DirectorySettingsCache` | Each directory's own settings and parent | Gossip, and expiry after a minute |
| `AmoebaNFS.fileHandles` | Open file handles | A failed handle is replaced |

NFS operations ask for the same inode several times. `AmoebaNFSOperationExecutor` makes each operation load it
once, and re-reads it for the next one, which is how a server notices the changes of others.

## Several servers

Tight coordination between servers is not a goal. A server sees its own changes immediately, but those of
others possibly a moment late, as ordinary reads do not wait for transactions that are still undecided. A file
just created through one server may briefly not exist on another.

Outdated reads must never damage stored data, however. Requirements catch nearly all cases. The remaining ones
use Aspen's *settled* reads, which do wait:

* Finding the segment that a write or truncate changes. A truncate by another server may have cut that segment
  off, and a write to it would be lost. `ContentTrees` keeps separate views of the index tree for this reason
* Reading the segment that a truncate shortens
* Re-reading the inode after an object was found missing or broken, before treating it as a permanent failure

One gap is accepted. The inode proves only its latest change. If the stores of a file's content have still not
applied the one before it either, another server can miss that one, and keep the old content cached until the
file changes again. This takes two changes in quick succession and lagging stores, so it is rare. It affects
only what is shown, not what is stored.

File locks are kept by nfs4j in the memory of each server, and are not shared.

## Directory settings

Each directory may set the three allocators and the implementations for new files and directories.
`FileSystem.effectiveSettings` walks from a directory up to the root and uses the nearest value of each. The
root always has all three allocators.

* Settings are used only when something is created. An inode records its own data allocator and segment size,
  and tree roots contain their node allocator. Existing files never depend on their ancestors, so moving one
  does not affect its storage
* The cache holds each directory's own settings and nothing inherited. A change thus invalidates a single
  entry, whatever the size of the subtree
* The server that makes a change sends a gossip message (`SettingsGossip`). Gossip can be lost, so cached
  entries also expire
* Moves send no gossip as they are too common. Other servers follow once their entries expire

## Pluggable implementations

Each inode names its `FileImplementation` by UUID. The implementation creates inodes, loads live objects from
them and deletes their content. There is one trait per file type, such as `RegularFileImplementation`. The
only implementations at present are those in `SimpleImplementations`.

To add one:

1. Implement the trait of the file type, with a new UUID that never changes
2. Add it to `StaticTypeRegistry`, along with any root managers and durable tasks it needs
3. Deploy it to every server of the filesystem before using it
4. Select it on a directory with `amoebafs set-implementation`

A server that lacks an implementation fails to load the inodes that use it, and refuses to delete them, since
their content would be leaked.

## The NFS layer

`AmoebaNFS` implements nfs4j's `VirtualFileSystem`. It is kept thin: it translates types, waits for futures
and maps errors to NFS status codes (`blockingCall`). Each operation blocks its thread for its entire Aspen
I/O, which is why the server has 256 workers.

Permissions are checked by nfs4j's `PseudoFs`, which wraps `AmoebaNFS` and uses the mode and owner it reports.
The core file system does no permission checks. [Backlog.txt](../Backlog.txt) lists the rules this arrangement
cannot enforce.

Two error mappings are worth knowing. A deleted inode is reported as `STALE`, and a transient read failure as
`DELAY`, which makes the client retry instead of failing the application.

## Finding your way around the code

The package root is `src/main/scala/io/github/aspen_ddp/amoebafs/`.

| To understand | Read |
|---|---|
| The stored formats | `src/main/protobuf/amoebafs.proto`, `Inode.scala`, `InodePointer.scala` |
| Creating and loading a filesystem | `impl/simple/SimpleFileSystem.scala` |
| How inodes are found, loaded and shared | `FileSystem.scala`, `impl/simple/SimpleInodeTable.scala` |
| Directory operations | `Directory.scala` for retries and moves, `impl/simple/SimpleDirectory.scala` for changes of entries |
| The operation queue and retries | `impl/simple/SimpleBaseFile.scala` |
| Reading and writing files | `impl/simple/SimpleFileHandle.scala`, then `SimpleFile.scala` and `SimpleFileContent.scala` beside it |
| Deletion | `impl/simple/InodeRemoval.scala`, and the `Delete...ContentTask` classes |
| Settings | `DirectorySettings.scala`, `DirectorySettingsCache.scala` |
| NFS | `nfs/AmoebaNFS.scala` |
| The command line | `cmdline/Main.scala` |

A good first exercise is to follow one operation all the way down. For `mkdir`, that is `AmoebaNFS.mkdir`,
`Directory.createDirectory`, `prepareCreateDirectory`, `SimpleDirectory.prepareCreateInode` and
`SimpleInodeTable.prepareInodeAllocation`.

Tests mirror the packages under `src/test`. They run a complete Aspen system in memory, using fixtures from
Aspen's test jar. `FilesSystemTestSuite` is the base of most file system tests, and `DirectorySuite` and
`SimpleFileContentSuite` show the core behavior. `LaggingStores` delays individual stores, for testing races
between servers.

The designs behind the larger features, with the alternatives considered, are in
[docs/superpowers/specs/archive](superpowers/specs/archive). They are dated and not kept current.

## Rules for changes

* Every transaction must contain a write that invalidates its own requirements (Aspen's *pin rule*), so that
  it cannot be applied twice. Aspen rejects those that do not, unless they are marked `replaySafe`
* A transaction may update each object only once. This is why `SimpleDirectory.prepareTouch` runs last, and
  does nothing if the tree operation has already written the inode
* The transaction that allocates an object must also store its pointer, or the object is leaked
* Any change of a file's content or a directory's entries must write the inode
* A retried operation must re-read what it depends on, and must stop on permanent errors
* A type's UUID must never change, as inodes and task objects contain it
* Only Aspen's public API may be used. `AspenBoundarySuite` enforces this
