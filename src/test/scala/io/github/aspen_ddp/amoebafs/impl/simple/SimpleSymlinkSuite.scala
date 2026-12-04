package io.github.aspen_ddp.amoebafs.impl.simple

import io.github.aspen_ddp.amoebafs.impl.simple.SimpleSymlink.SetSymLink
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class SimpleSymlinkSuite extends AnyFunSuite with Matchers:

  test("SetSymLink compares and hashes by content"):
    def make(i: Int) = SetSymLink(Array[Byte](i.toByte, 0))
    make(1) shouldBe make(1)
    make(1).hashCode shouldBe make(1).hashCode
    make(1) should not be make(2)
