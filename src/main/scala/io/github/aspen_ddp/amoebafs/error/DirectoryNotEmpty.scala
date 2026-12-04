package io.github.aspen_ddp.amoebafs.error

import io.github.aspen_ddp.amoebafs.DirectoryPointer

case class DirectoryNotEmpty(pointer: DirectoryPointer) extends FSError
