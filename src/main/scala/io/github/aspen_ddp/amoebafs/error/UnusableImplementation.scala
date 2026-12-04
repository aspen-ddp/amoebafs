package io.github.aspen_ddp.amoebafs.error

import io.github.aspen_ddp.amoebafs.FileType

import java.util.UUID

/** This process has no implementation of `fileType` registered under `typeUUID`, so cannot create files with it */
case class UnusableImplementation(typeUUID: UUID, fileType: FileType.Value)
  extends FSError(s"No implementation of file type $fileType is registered as $typeUUID")
