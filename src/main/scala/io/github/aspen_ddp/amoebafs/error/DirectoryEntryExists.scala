package io.github.aspen_ddp.amoebafs.error

import io.github.aspen_ddp.amoebafs.DirectoryPointer

case class DirectoryEntryExists(pointer: DirectoryPointer, name: String) extends FSError {
  override def toString: String = s"$name already exists in directory ${pointer.uuid}"
}
