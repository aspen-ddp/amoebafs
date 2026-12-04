package io.github.aspen_ddp.amoebafs.impl

import io.github.aspen_ddp.aspen.{client, common, server}
import io.github.aspen_ddp.aspen.client.TypeRegistry
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class StaticTypeRegistrySuite extends AnyFunSuite with Matchers:

  test("the AmoebaFS types register beside Aspen's built-in ones without duplicates"):
    noException should be thrownBy TypeRegistry(common.TypeFactories.factories, client.TypeFactories.factories,
      server.TypeFactories.factories, StaticTypeRegistry.factories)
