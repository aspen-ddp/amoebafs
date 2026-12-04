package io.github.aspen_ddp.amoebafs.cmdline

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** Runs the launcher script from a stand-in repository, whose classpath cache is fresh so it never starts sbt, with a
  * stand-in java that prints how it was called.
  */
class LauncherSuite extends AnyFunSuite with Matchers:

  private val programMain = "io.github.aspen_ddp.amoebafs.cmdline.Main"

  private case class Launch(exitCode: Int, cwd: String, mainClass: String, args: List[String])

  private class Sandbox(val dir: os.Path):
    val repo: os.Path = dir / "repo"
    val bin: os.Path = dir / "bin"
    private val jdk = dir / "jdk"

    os.makeDir.all(bin)
    os.makeDir.all(repo / "classes")
    os.write(repo / "target" / "amoebafs-classpath", (repo / "classes").toString, createFolders = true)
    os.makeDir.all(jdk / "bin")

    // A child process writes the two executables. A process another suite forks while this one has them open for
    // writing would inherit the descriptor, and running them would then fail with "Text file busy".
    os.proc("bash", "-c", "cp \"$1\" \"$2\" && cat > \"$3\" && chmod 755 \"$2\" \"$3\"", "setup",
      os.pwd / "amoebafs", repo / "amoebafs", jdk / "bin" / "java").call(
      stdin = "#!/bin/bash\nprintf '%s\\n' \"$PWD\" \"$@\"\nexit ${FAKE_RC:-0}\n")

    def launch(command: os.Path, args: Seq[String] = Nil, cwd: os.Path = dir, rc: Int = 0,
               env: Map[String, String] = Map.empty): Launch =
      val r = os.proc(command, args).call(cwd = cwd, check = false, mergeErrIntoOut = true,
        env = Map("JAVA_HOME" -> jdk.toString, "FAKE_RC" -> rc.toString, "ASPEN_COMPILE" -> "") ++ env)
      val lines = r.out.lines().toList
      withClue(s"launcher output: $lines\n"):
        val cp = lines.indexOf("-cp")
        cp should be > 0
        Launch(r.exitCode, lines.head, lines(cp + 2), lines.drop(cp + 3))

  private def withSandbox(fn: Sandbox => Unit): Unit =
    // The real path, as the launched process reports its working directory, in case the temp directory is a link
    val dir = os.Path(os.temp.dir(prefix = "amoebafs-launcher", deleteOnExit = false).toNIO.toRealPath())
    try
      fn(Sandbox(dir))
    finally
      os.remove.all(dir)

  test("the launcher runs amoebafs"):
    withSandbox: s =>
      s.launch(s.repo / "amoebafs").mainClass shouldBe programMain

  test("links to the launcher, chained and relative ones too, run it from its own repository"):
    withSandbox: s =>
      os.symlink(s.bin / "other", s.repo / "amoebafs")
      os.symlink(s.bin / "relative", os.rel / "other")
      s.launch(s.bin / "other").mainClass shouldBe programMain
      s.launch(s.bin / "relative").mainClass shouldBe programMain

  test("arguments, the working directory and the exit status pass through"):
    withSandbox: s =>
      val r = s.launch(s.repo / "amoebafs", Seq("a b", "rel/path"), cwd = s.bin, rc = 7)
      r.exitCode shouldBe 7
      r.cwd shouldBe s.bin.toString
      r.args shouldBe List("a b", "rel/path")

  test("an Aspen jar newer than the cached classpath makes the launcher ask sbt for it again"):
    withSandbox: s =>
      val jar = s.dir / "ivy" / "aspen_3.jar"
      val cache = s.repo / "target" / "amoebafs-classpath"
      os.write(jar, "", createFolders = true)
      os.write.over(cache, s"${s.repo / "classes"}:$jar")

      // A stand-in sbt, first on the PATH, that records its runs and prints the same classpath
      os.proc("bash", "-c", "cat > \"$1\" && chmod 755 \"$1\"", "setup", s.bin / "sbt").call(
        stdin = s"#!/bin/bash\necho run >> '${s.dir / "sbt-runs"}'\necho '${os.read(cache)}'\n")
      val env = Map("PATH" -> s"${s.bin}:${sys.env("PATH")}")
      def sbtRuns: Int = if os.exists(s.dir / "sbt-runs") then os.read.lines(s.dir / "sbt-runs").size else 0

      val now = System.currentTimeMillis()
      os.mtime.set(jar, now - 60000)
      s.launch(s.repo / "amoebafs", env = env).mainClass shouldBe programMain
      sbtRuns shouldBe 0

      os.mtime.set(jar, now - 10000)
      os.mtime.set(cache, now - 30000)
      s.launch(s.repo / "amoebafs", env = env).mainClass shouldBe programMain
      sbtRuns shouldBe 1
