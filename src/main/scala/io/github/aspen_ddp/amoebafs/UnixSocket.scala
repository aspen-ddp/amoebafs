package io.github.aspen_ddp.amoebafs

trait UnixSocket extends BaseFile {
  val pointer: UnixSocketPointer
}
