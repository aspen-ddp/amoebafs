package io.github.aspen_ddp.amoebafs.cmdline

import io.github.aspen_ddp.amoebafs.*
import io.github.aspen_ddp.amoebafs.impl.simple.{FilesSystemTestSuite, SimpleFileSystem}
import io.github.aspen_ddp.aspen.client.{GroupObjectAllocatorId, PoolObjectAllocatorId}
import io.github.aspen_ddp.aspen.cmdline.ConfigError
import io.github.aspen_ddp.aspen.common.metadata.IDAPolicy
import io.github.aspen_ddp.aspen.common.pool.PoolId
import io.github.aspen_ddp.aspen.common.util.runSequentially

import java.util.UUID
import scala.concurrent.Future

class CreateCommandSuite extends FilesSystemTestSuite:

  private def create(fsName: String, allocator: String, inode: Option[String] = None,
                     directory: Option[String] = None, data: Option[String] = None): Future[UUID] =
    CreateCommand.create(client, fsName, allocator, inode, directory, data)

  /** The settings of the root directory of the filesystem `fsName` */
  private def rootSettings(fsName: String): Future[DirectorySettings] =
    for
      _ <- waitForTransactionsToComplete()
      f <- SimpleFileSystem.load(client, fsName)
      root <- f.loadRoot()
      (inode, _) <- root.getInode()
    yield
      inode.settings

  private def allocators(inode: PoolId, directory: PoolId, data: PoolId): DirectorySettings =
    DirectorySettings(Some(PoolObjectAllocatorId(inode)), Some(PoolObjectAllocatorId(directory)),
      Some(PoolObjectAllocatorId(data)))

  /** The message of `f`'s failure, which must be one line for the user */
  private def refusal(f: => Future[Any]): Future[String] =
    for
      err <- f.failed
      _ <- waitForTransactionsToComplete()
    yield
      err shouldBe a [ConfigError]
      err.getMessage should not include "\n"
      err.getMessage

  atest("allocators are given by name or UUID, and default to the filesystem's"):
    for
      a <- servedPool("a")
      b <- servedPool("b")
      _ <- create("one", "a-1")
      one <- rootSettings("one")
      _ <- create("two", a.uuid.toString, inode = Some("b-1"), data = Some(b.uuid.toString))
      two <- rootSettings("two")
    yield
      one should be (allocators(a, a, a))
      two should be (allocators(b, a, b))

  atest("an allocator named none is an ordinary one"):
    for
      groupId <- client.createAllocationGroup("none", level = 0, ida = Some(net.ida))
      _ <- waitForTransactionsToComplete()
      _ <- servedPool("a", allocationGroups = List(groupId))
      _ <- create("one", "none", data = Some("none"))
      settings <- rootSettings("one")
    yield
      val none = Some(GroupObjectAllocatorId(groupId))
      settings should be (DirectorySettings(none, none, none))

  atest("what cannot be used is refused, and the name stays free"):
    val refused = List(
      (() => create("one", "no-such")) -> List("'no-such'"),
      (() => create("one", "a-1", inode = Some("typo-i"))) -> List("'typo-i'"),
      (() => create("one", "a-1", directory = Some("typo-d"))) -> List("'typo-d'"),
      (() => create("one", "a-1", data = Some("typo-c"))) -> List("'typo-c'"),
      (() => create("one", "any")) -> List("'any'", "--data"),
      (() => create("one", "a-1", data = Some("any"))) -> List("'any'", "no fixed IDA"))
    for
      any <- client.createAllocationGroup("any", level = 0, idaPolicy = IDAPolicy.AllowAll)
      _ <- waitForTransactionsToComplete()
      _ <- servedPool("a", allocationGroups = List(any))
      messages <- runSequentially(refused)((attempt, _) => refusal(attempt()))
      names <- client.listRegisteredIds(FileSystem.RegistryNamespace)
    yield
      for
        (message, (_, expected)) <- messages.zip(refused)
        text <- expected
      do
        message should include (text)
      names shouldBe empty

  atest("a name already taken is refused"):
    for
      _ <- servedPool("a")
      id <- create("one", "a-1")
      _ <- waitForTransactionsToComplete()
      message <- refusal(create("one", "a-1"))
      names <- client.listRegisteredIds(FileSystem.RegistryNamespace)
    yield
      message should be ("A filesystem named 'one' already exists")
      names should be (List("one" -> id))
