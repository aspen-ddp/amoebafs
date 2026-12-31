# AmoebaFS

**A distributed file system that lets you choose where your data lives, and change your mind later.**

AmoebaFS is a distributed file system built on top of [Aspen](https://github.com/aspen-ddp/aspen).
The goal of AmoebaFS isn't to build a better Ceph or Gluster, rather it is intended
to provide a distributed system with maximal flexibility and the ability to adapt,
on-the-fly to a changing runtime environment, hence the name.

To clients it looks like any other NFS server: mount it with the NFS client already in your
operating system and use it like a local POSIX file system. Underneath, it works quite differently.

## Placement is a decision, not a hash

Most distributed file systems decide where data goes with a formula. A hash, a placement map or a
sharding scheme turns a file's name or ID into a set of servers. This scales well, but it has a cost:
data goes where the formula says. You can tune the formula, but you cannot simply say "this directory
lives in Sacramento, on flash", and when the hardware changes, the cluster rebalances.

AmoebaFS has no formula. Aspen, the platform underneath it, stores data in objects that are found
through pointers, the way a C program finds data in memory. Every inode, every directory node and every
chunk of file content records exactly which storage pool it lives in, and a storage pool is assigned to 
a set of drives in a place you choose, with the replication or erasure coding you choose. Placement 
becomes something you decide, per directory, while the file system is running. And if you change your
mind about where you want the data to reside, you can move it on-the-fly.

Two more things follow from building on Aspen:

* **Every change is a transaction.** Aspen updates any number of objects atomically. A rename that moves
  a file between directories and replaces another is one transaction. There is no journal to replay, no
  partial state to repair and no `fsck`
* **The file system is software, not a fixed format.** Every inode records which implementation owns it.
  New kinds of files and directories can be added beside the existing ones, in the same file system, and
  selected per directory. This is what makes AmoebaFS a good base for experiments that would mean a new
  file system anywhere else

## What it can do today

### Put every subtree where it belongs

Inodes, directories and file content each come from their own allocator, an Aspen storage pool or
allocation group, and each can be set on any directory. Everything created below it follows, until a
directory further down says otherwise. One global namespace can span continents while every part of it
lives on the right hardware in the right place:

| Directory | Inodes and directories | File content |
|---|---|---|
| `/` | Replicated across regions, NVMe | Erasure-coded across regions, HDD |
| `/sacramento` | NVMe in Sacramento | HDD in Sacramento |
| `/sacramento/scratch` | Inherited: NVMe in Sacramento | NVMe in Sacramento |
| `/dallas` | NVMe in Dallas | HDD in Dallas |

Metadata goes on fast flash, where small random reads are cheap, and bulk data on inexpensive disks.
Settings change with one command while clients keep working, and nothing has to be looked up when
data is read, because every object already points to where it lives.

And because Aspen can move a storage pool to other drives or another site while it is in use, the
layout is never final. If the Sacramento office moves to Dallas, rename the directory and migrate its
pools to Texas. Clients never notice.

### Erasure coding that behaves like a disk

Erasure coding saves a lot of space over replication, but most systems only use it for data written
once and read whole, because changing a few bytes means rewriting and re-encoding the entire object.
AmoebaFS doesn't have that problem.

File content is stored in segments of up to 4 MiB. In a pool using Aspen's `random-access-reed-solomon`
erasure code and its `fsif` (Fixed Size Indexed File) storage backend:

* Reads fetch only the bytes they need
* Appends send only the new data and its parity
* Overwrites read and write little more than the bytes being replaced

Databases, logs, VM images and other workloads with small writes into big files get the space efficiency
of erasure coding with the access patterns of a normal file system. Aspen's
[Operation](https://github.com/aspen-ddp/aspen/blob/main/docs/Operation.md#fsif-pools) document
describes how to create FSIF pools. Replicated pools support ranged I/O too, and pools using the
plain `reed-solomon` code also work, though every partial update rewrites a whole segment.

### Never inconsistent, never in need of repair

* **Atomic metadata.** Creates, links, unlinks and renames, including renames between directories and
  renames that replace an existing entry, happen completely or not at all. Each write to a segment
  updates the file's size and modification time in the same transaction
* **Crash-only.** There is no clean shutdown, because none is needed. Kill any server at any time.
  Freeing the content of deleted and truncated files is a durable task: if the server running it dies,
  another one finishes the job
* **Stateless servers.** All state lives in Aspen, so any number of NFS servers can serve the same file
  system, and servers can be added, removed and restarted freely
* **Self-healing storage.** Aspen repairs missed updates and rebuilds lost drives while the file system
  stays online

### A file system you can extend

Each inode names its implementation by a UUID that never changes, so several implementations of
regular files or directories can live side by side in one file system. Like allocators, they are chosen
per directory: `/logs` could use files built for appending while `/vm-images` uses files built for
random writes, and the rest of the tree stays as it is. Adding one is a matter of implementing a Scala
trait, registering it and selecting it with `amoebafs set-implementation`. The
[Architecture](docs/Architecture.md#pluggable-implementations) document walks through it. Only the
`simple` implementation exists so far, and this is where the most interesting work is waiting.

### And everything you expect from a file system

* Regular files, directories, symlinks, hard links, FIFOs, sockets and device nodes. Files may be
  sparse, and Unix permissions are enforced
* Writes are buffered and merged for throughput, and are durable once the client's `fsync` returns
* Directories, file indexes and the inode table are distributed B-Tree-like structures that grow with
  their content. Listing a huge directory reads only the entries returned
* Many file systems can share one Aspen system, each with its own name and its own storage pools

## What it could do tomorrow

The per-directory allocators and pluggable implementations are general mechanisms, and they leave a
lot of room. Some directions this codebase could go:

* **Tiered storage.** Every write lands on NVMe and migrates to slower media in the background. Track
  hot and cold data and move it between tiers as its use changes
* **Geo-caching.** A geo-dispersed base file system with a cache of hot files at each site
* **Snapshots.** A Btrfs-style copy-on-write implementation with snapshots
* **Layered file systems.** A UnionFS-style read-only base with copy-on-write into writable layers
* **Space savings.** Background compression and deduplication
* **Specialized files.** Implementations tuned for concurrent writers, or for append-only logs
* **Cross-application transactions.** Every application built on Aspen shares one transaction model.
  A single atomic transaction could create a file in AmoebaFS, update a block device from
  [amoebadisk](https://github.com/aspen-ddp/amoebadisk) and record the change in an application of
  your own, with no two-phase commit to engineer

Each one can be added without a new file system or a migration, beside what already exists, and
switched on directory by directory.

## Status

AmoebaFS is experimental. The core functionality is implemented and tested against a whole in-memory
Aspen system, but it has seen little practical use. It is about 6,000 lines of Scala 3, and a good
example of how to design a system on top of Aspen. The [Architecture](docs/Architecture.md) document
describes its design and is the place to start with the code. Aspen's
[Readme](https://github.com/aspen-ddp/aspen/blob/main/README.md) and
[Architecture](https://github.com/aspen-ddp/aspen/blob/main/docs/Architecture.md) documents cover the
platform underneath.

Current limitations:

* Access control lists, pNFS and NFSv3 are not supported
* File locks are held by each NFS server separately, so they do not protect against clients of another
* Changes made through one server can take a moment to show on the others
* `df` shows placeholder values, as there is no usage accounting or quotas yet
* Device nodes created over NFS lose their major and minor numbers, a limitation of the NFS library
* Some of the finer POSIX permission rules, such as the sticky bit, are not enforced.
  [Backlog.txt](Backlog.txt) lists these and other open issues

## Getting started

<p align="center">
  <img src="assets/amoebafs-demo.png" alt="Amoeba NFS Demo Architecture" width="700">
</p>

### Building

AmoebaFS uses Aspen as a library. Aspen is not published to a public repository yet, so build it first.
This needs a JDK, version 22 or newer, and sbt (the Scala Build Tool):

```
git clone https://github.com/aspen-ddp/aspen.git
cd aspen
git submodule update --init
sbt publishLocal
```

Then, in a checkout of this repository beside it:

```
sbt compile
```

Run `sbt publishLocal` in Aspen again after any change to it that should be seen here. `sbt test` runs
the tests, which need no running Aspen system.

### Running an Aspen system

From the Aspen checkout, these commands create a system under `/tmp/aspen-test` and run its host.
[Aspen's Readme](https://github.com/aspen-ddp/aspen#running-an-aspen-system) explains them:

```
mkdir -p /tmp/aspen-test
./aspen bootstrap /tmp/aspen-test/bootstrap-host bootstrap-host 127.0.0.1 replication 2 3 3 \
    --output-client-config /tmp/aspen-test/aspen-client-config.yaml
./aspen host /tmp/aspen-test/bootstrap-host
```

### Creating and serving a file system

In a second terminal, from the checkout of this repository, point the `amoebafs` commands at the
system's client config and create a file system. It is stored in the storage pool or allocation group
given. In a freshly bootstrapped system, use the storage pool `aspen-bootstrap`. Any number of file
systems may coexist, each under its own name; `./amoebafs list` shows them.

```
export ASPEN_CLIENT_CONFIG=/tmp/aspen-test/aspen-client-config.yaml
./amoebafs create myfs aspen-bootstrap
```

Every command finds the client config the way Aspen's own CLI does: `--config <file>` or
`--system <name>`, else the `ASPEN_CLIENT_CONFIG` or `ASPEN_SYSTEM` environment variable, else
`aspen-client-config.yaml` in the current directory or a parent. See "Selecting a system" in
[Aspen's operation guide](https://github.com/aspen-ddp/aspen/blob/main/docs/Operation.md).

Then start the NFS server. Only NFSv4.1 is served, on TCP port 2049. No rpcbind service is needed.

```
./amoebafs serve myfs
```

### Mounting

Mount it like any other NFS file system. On Linux, to mount it at `/mnt`:

```
mount -v -t nfs4 -o "vers=4.1" <Server IP Address>:/ /mnt
```

## Directory settings

A file system is created on a storage pool or an allocation group, its allocator. By default,
everything in it is stored there. Settings on a directory choose other storage pools or allocation
groups for what is created in and below it, and the implementations of new files and directories.

`create` gives the root directory its allocators: the file system's, or those named by the options
`--inode`, `--directory` and `--data`. They also hold the root directory's own inode and tree. This
creates a file system on the allocation group `nvme`, with the content of files on spinning disks:

```
$ ./amoebafs create --data archive-hdd myfs nvme
```

The inode table and the file system's internal objects, such as its tasks, always stay in the file
system's allocator.

| Setting | Option | Applies to | Taken when |
|---|---|---|---|
| Inode allocator | `set-allocator --inode` | The inodes of all file types | The inode is created |
| Directory allocator | `set-allocator --directory` | The trees of directories, and the index trees of files | The directory or file is created |
| Data allocator | `set-allocator --data` | The content of files | The file is created |
| File implementation | `set-implementation --file` | Regular files | The file is created |
| Directory implementation | `set-implementation --directory` | Directories | The directory is created |

* Symlinks, sockets, FIFOs and devices always use the `simple` implementation
* Each setting is independent. The nearest directory that has it applies, starting with the
  one the new entry is created in. The root directory always has all three allocators, which
  can be replaced but not removed. Without an implementation setting, `simple` is used
* Settings affect only what is created afterwards. The directory's own inode and tree stay
  where they are, and an existing file keeps its data allocator, also when it grows
* A moved directory inherits from its new ancestors for what is created in it from then on
* An allocator is given by the name or UUID of a storage pool or allocation group. File
  content needs a pool, or a group with a fixed IDA
* An implementation is `simple` or a type UUID, which all servers of the file system must have
* `none` removes a setting, so that the parent directory's applies again. An allocator that
  is named `none` can be given by its UUID
* A creation fails if its setting cannot be used, for example when a group has no pools. It
  never falls back to another allocator or implementation

Running servers usually follow a change of settings at once, but it can take them up to a minute.
After a move, other servers may take up to a minute to use the settings of the new ancestors.

Paths are absolute within the file system, and symlinks in them are not followed. To store everything
new below `/foo/bar` on NVMe, except for the content of files, which goes to spinning disks in the whole
file system:

```
$ ./amoebafs set-allocator --inode nvme-1 --directory nvme-1 myfs /foo/bar
$ ./amoebafs set-allocator --data archive-hdd myfs /
$ ./amoebafs show-allocator myfs /foo/bar/baz
Inode:      pool   nvme-1       5c0c7a52-52e1-4d0b-9b0e-0d6b6d1f3c11  set on /foo/bar
Directory:  pool   nvme-1       5c0c7a52-52e1-4d0b-9b0e-0d6b6d1f3c11  set on /foo/bar
Data:       group  archive-hdd  91ab3f0e-7c36-4a53-8f4d-2b1f0a9c6e77  set on /
```

`show-allocator` shows what a new entry in a directory gets, and where each setting comes from. For a
file, it shows what the file itself uses. `show-implementation` does the same for the implementations.
