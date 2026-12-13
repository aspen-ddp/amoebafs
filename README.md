# AmoebaFS

AmoebaFS is a distributed file system built on top of [Aspen](https://github.com/aspen-ddp/aspen).
The goal of AmoebaFS isn't to build a better Ceph or Gluster, rather it is intended
to provide a distributed system with maximal flexibility and the ability to adapt,
on-the-fly to a changing runtime environment, hence the name. 

Presently, AmoebaFS consists of a simple and straight-forward implementation
of a traditional POSIX file system that is exported to the outside world as NFSv4.1
via the dCache NFS library. Aspen is an extremely flexible system though and AmoebaFS
can take advantage of that in a number of ways. It already has a few unique tricks up
its sleeve, which are described in the next section, and there are a lot of directions
this codebase could go in the future. To name a few:

* UnionFS style system. Read-only root w/ CopyOnWrite to writable layers
* All writes to NVMe w/ background migration to slower media
* Track hot/cold data and migrate between storage media
* Geo-dispersed base FS with per-site cache for hot files
* Background compression / deduplication
* Btrfs-style COW implementation with snapshotting support
* Additional File implementations, selected by the type UUID in the Inode
  * Could have implementation optimized for concurrent write access
  * Optimizations for append-only log files

## Current Status

AmoebaFS is very much in the experimental stage at the moment. The core functionality is implemented
but it has seen little practical testing. It consists of about 4k lines of code and is a good example
of how to design a system on top of Aspen. AmoebaFS's own [Architecture](docs/Architecture.md) document describes
its design and is the place to start with the codebase. Please refer to Aspen's [Readme](https://github.com/aspen-ddp/aspen/blob/main/README.md) and
[Architecture](https://github.com/aspen-ddp/aspen/blob/main/docs/Architecture.md) documents for additional information.

### Placement by media type and region

Inodes, directories and file content are each allocated from their own allocator, which is an
Aspen storage pool or allocation group. Inodes and directories can therefore be kept on NVMe, where
small random reads are fast, while bulk data goes to spinning disks.

Allocators are assigned through the directory hierarchy. Each of the three can be set on any
directory and applies to everything created in and below it, until a directory further down
overrides it. Settings can be changed while the filesystem is in use. They take effect for new files
and directories, and existing ones stay where they are.

As Aspen's storage pools are placed on sets of storage devices, which may be organized by location
as well as by media type, this can be used to isolate portions of a global file system to specific
regions, and to specific media types within those regions. For example:

| Directory | Inodes and directories | File content |
|---|---|---|
| `/` | Replicated across regions, NVMe | Erasure-coded across regions, HDD |
| `/sacramento` | NVMe in Sacramento | HDD in Sacramento |
| `/sacramento/scratch` | Inherited: NVMe in Sacramento | NVMe in Sacramento |
| `/dallas` | NVMe in Dallas | HDD in Dallas |

The one exception is the inode table, which maps inode numbers to inodes. There is one per
filesystem, and it stays in the allocator the filesystem was created on. See
[Directory settings](#directory-settings) for the details and the commands.

### Efficient I/O on erasure-coded files

File content is stored in segments of up to 4 MiB, each a separate Aspen object. The best home for
them is a pool that combines two of Aspen's options:

* The `random-access-reed-solomon` IDA, an erasure code laid out so that objects can be appended to,
  read in byte ranges and partially overwritten
* The `fsif` (Fixed Size Indexed File) storage backend, which is designed for large numbers of
  similarly sized objects and handles appends and small writes into large ones efficiently

With these, reads fetch only the parts of a segment they need, appends send only the new data and its
parity, and overwrites read and write little more than the bytes being replaced. The entire
erasure-coded object does not have to be rewritten for every small change, which is something
existing object storage systems rarely support. Bulk data gets the space efficiency of erasure
coding without giving up normal file system access patterns.

Replicated pools support ranged I/O as well. Pools using the plain `reed-solomon` IDA also work for
file content but every partial update rewrites a whole segment. Aspen's
[Operation](https://github.com/aspen-ddp/aspen/blob/main/docs/Operation.md#fsif-pools) document
describes how to create FSIF pools.

### Other highlights

* **POSIX file types and operations** - Regular files, directories, symlinks, hard links, FIFOs,
  sockets and device nodes. Files may be sparse, and Unix permissions are enforced
* **Atomic metadata operations** - Creates, links, unlinks and renames, including those that move an
  entry between directories or replace an existing one, are each a single Aspen transaction. They
  happen completely or not at all. Likewise, each write to a segment updates the file's size and
  modification time in the same transaction
* **Crash-only design** - There is no clean shutdown and no fsck. Servers may be killed at any time.
  The content of deleted and truncated files is freed by durable tasks, which another server
  resumes if the one running them dies
* **NFS durability semantics** - Writes are buffered and merged for throughput, and are durable once
  the client's `fsync` returns
* **Multiple servers** - Any number of NFS servers can serve the same filesystem, as all of its state
  is in Aspen. Changes made through one server can take a moment to show on the others
* **Multiple filesystems** - Many filesystems can share one Aspen system, each with its own name and
  its own choice of pools
* **Scalable directories** - Directories, file indexes and the inode table are distributed B-Tree-like
  structures that grow with their content. Listing a large directory reads only the entries returned
* **Pluggable implementations** - Each inode records the type of its implementation, so different
  file and directory implementations can coexist in one filesystem. They are selected through the
  directory hierarchy, just as allocators are. Only the `simple` one exists so far
* **Online operations from Aspen** - Pools can be added to allocation groups, migrated to other devices
  or sites, and rebuilt after the loss of a drive, all while the filesystem is in use

### Current limitations

* Access control lists, pNFS and NFSv3 are not supported
* File locks are held by each NFS server separately, so they do not protect against clients of another
* `df` shows placeholder values, as there is no usage accounting or quotas yet
* Device nodes created over NFS lose their major and minor numbers, a limitation of the NFS library
* Some of the finer POSIX permission rules, such as the sticky bit, are not enforced.
  [Backlog.txt](Backlog.txt) lists these and other open issues

## Building
AmoebaFS uses [Aspen](https://github.com/aspen-ddp/aspen) as a library. Aspen is not published to a public repository yet, so build it first. This
needs a JDK, version 22 or newer, and sbt (the Scala Build Tool):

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

Run `sbt publishLocal` in Aspen again after any change to it that should be seen here. `sbt test` runs the tests, which
need no running Aspen system.

## Running the server

<p align="center">
  <img src="assets/amoebafs-demo.png" alt="Amoeba NFS Demo Architecture" width="700">
</p>

First start an Aspen system. From the Aspen checkout, these commands create one under
`/tmp/aspen-test` and run its host. [Aspen's Readme](https://github.com/aspen-ddp/aspen#running-an-aspen-system)
explains them:
```
mkdir -p /tmp/aspen-test
./aspen bootstrap /tmp/aspen-test/bootstrap-host bootstrap-host 127.0.0.1 replication 2 3 3 \
    --output-client-config /tmp/aspen-test/aspen-client-config.yaml
./aspen host /tmp/aspen-test/bootstrap-host
```

In a second terminal, from the checkout of this repository, point the `amoebafs` commands at the
system's client config and create a filesystem. It is stored in the storage pool or allocation
group given. In a freshly bootstrapped system, use the storage pool `aspen-bootstrap`. Any number
of filesystems may coexist, each under its own name; `./amoebafs list` shows them.
```
export ASPEN_CLIENT_CONFIG=/tmp/aspen-test/aspen-client-config.yaml
./amoebafs create myfs aspen-bootstrap
```

Every command finds the client config the way Aspen's own CLI does: `--config <file>` or
`--system <name>`, else the `ASPEN_CLIENT_CONFIG` or `ASPEN_SYSTEM` environment variable, else
`aspen-client-config.yaml` in the current directory or a parent. See "Selecting a system" in
[Aspen's operation guide](https://github.com/aspen-ddp/aspen/blob/main/docs/Operation.md).

Then launch the AmoebaFS NFS server process to allow clients to attach to the file system via the
normal NFS mounting process for the client machine. Only NFSv4 (4.1) is served, on TCP port
2049; NFSv3 is not supported, and no rpcbind service is needed.
```
./amoebafs serve myfs
```

To use the AmoebaFS file system, just mount it like you would any other NFS filesystem. On Linux,
execute the following to mount it at /mnt:
```
umount -f /mnt; mount -v -t nfs4 -o "vers=4.1" <Server IP Address>:/ /mnt
```

## Directory settings

A filesystem is created on a storage pool or an allocation group, its allocator. By default,
everything in it is stored there. Settings on a directory choose other storage pools or
allocation groups for what is created in and below it, for example to keep one subtree on NVMe
and another on spinning disks. They also choose the implementations of new files and
directories.

`create` gives the root directory its allocators: the filesystem's, or those named by the
options `--inode`, `--directory` and `--data`. They also hold the root directory's own inode
and tree. This creates a filesystem on the allocation group `nvme`, with the content of files
on spinning disks:
```
$ ./amoebafs create --data archive-hdd myfs nvme
```
The inode table and the filesystem's internal objects, such as its tasks, always stay in the
filesystem's allocator.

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
* An implementation is `simple` or a type UUID, which all servers of the filesystem must have
* `none` removes a setting, so that the parent directory's applies again. An allocator that
  is named `none` can be given by its UUID
* A creation fails if its setting cannot be used, for example when a group has no pools. It
  never falls back to another allocator or implementation

Running servers usually follow a change of settings at once, but it can take them up to a
minute. After a move, other servers may take up to a minute to use the settings of the new
ancestors. Servers do not wait for each other: any change made through one can take a moment to
show on others.

Paths are absolute within the filesystem, and symlinks in them are not followed. To store
everything new below `/foo/bar` on NVMe, except for the content of files, which goes to
spinning disks in the whole filesystem:
```
$ ./amoebafs set-allocator --inode nvme --directory nvme myfs /foo/bar
$ ./amoebafs set-allocator --data archive-hdd myfs /
$ ./amoebafs show-allocator myfs /foo/bar/baz
Inode:      pool   nvme         5c0c7a52-52e1-4d0b-9b0e-0d6b6d1f3c11  set on /foo/bar
Directory:  pool   nvme         5c0c7a52-52e1-4d0b-9b0e-0d6b6d1f3c11  set on /foo/bar
Data:       group  archive-hdd  91ab3f0e-7c36-4a53-8f4d-2b1f0a9c6e77  set on /
```
`show-allocator` shows what a new entry in a directory gets, and where each setting comes
from. For a file, it shows what the file itself uses. `show-implementation` does the same for
the implementations.
