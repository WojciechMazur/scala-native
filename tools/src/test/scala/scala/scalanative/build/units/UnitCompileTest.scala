package scala.scalanative
package build
package units

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.jar.{JarEntry, JarOutputStream}

import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.Duration
import scala.sys.process._

import org.junit.Assert._
import org.junit.Assume.assumeFalse
import org.junit.Test

import scala.scalanative.buildinfo.ScalaNativeBuildInfo
import scala.scalanative.util.Scope

/* Library units, compiled apart in granular builds: what they export, what
 * they leave out and how programs using them link.
 */
class UnitCompileTest {

  private def withDir[T](body: Path => T): T = {
    val dir = Files.createTempDirectory("sn-unit-compile-test")
    try body(dir)
    finally IO.deleteRecursive(dir)
  }

  private val library =
    """package lib
      |
      |class Api {
      |  def answer(): Int = helper() + 1
      |  private def helper(): Int = 41
      |  @scala.scalanative.annotation.alwaysinline
      |  def inlined(): Int = inlinedHelper() * 2
      |  private def inlinedHelper(): Int = 21
      |  // Called directly: callers are left out too
      |  final def usesMissing(): Int = missing.Gone.value
      |  def callsMissing(): Int = usesMissing() + 1
      |  // Called through the virtual table: its slot calls a trap
      |  def virtualMissing(): Int = missing.Gone.value
      |  def callsVirtualMissing(): Int = virtualMissing() + 1
      |  def excludedByPattern(): Int = 7
      |}
      |""".stripMargin

  // The library refers to a class that is not on the classpath of programs
  private val missing =
    """package missing
      |object Gone { def value: Int = 1 }
      |""".stripMargin

  private def jar(classes: Path, target: Path): Path = {
    val out = new JarOutputStream(Files.newOutputStream(target))
    try {
      val stream = Files.walk(classes)
      try
        stream.forEach { file =>
          if (Files.isRegularFile(file)) {
            val name = classes.relativize(file).toString.replace('\\', '/')
            out.putNextEntry(new JarEntry(name))
            out.write(Files.readAllBytes(file))
            out.closeEntry()
          }
        }
      finally stream.close()
    } finally out.close()
    target
  }

  private def build(
      dir: Path,
      main: String,
      exclusions: Seq[String] = Nil,
      dynamic: Boolean = false,
      debugInfo: Boolean = false,
      textualIR: Boolean = false
  ): (Config, Either[Throwable, Path]) = {
    // Compiled together, then split into the library jar and the program
    val classes = Files.createDirectories(dir.resolve("classes"))
    val sources = Files.createDirectories(dir.resolve("sources"))
    IO.write(sources.resolve("Api.scala"), library)
    IO.write(sources.resolve("Gone.scala"), missing)
    IO.write(sources.resolve("Main.scala"), main)
    NIRCompiler.getCompiler(classes).compile(sources)
    val libClasses = Files.createDirectories(dir.resolve("lib-classes"))
    Files.move(classes.resolve("lib"), libClasses.resolve("lib"))
    // Missing from the classpath of programs
    IO.deleteRecursive(classes.resolve("missing"))
    val libJar = jar(libClasses, dir.resolve("lib.jar"))
    // Found next to the jar, like sources fetched by build tools
    val libSources = Files.createDirectories(dir.resolve("lib-sources/lib"))
    IO.write(libSources.resolve("Api.scala"), library)
    jar(libSources.getParent(), dir.resolve("lib-sources.jar"))
    val appClasses = classes

    val classpath = ScalaNativeBuildInfo.nativeRuntimeClasspath
      .split(File.pathSeparator)
      .filter(_.nonEmpty)
      .map(Paths.get(_))
      .toSeq :+ libJar :+ appClasses
    val config = Config.empty
      .withBaseDir(dir.resolve("build"))
      .withModuleName("app")
      .withClassPath(classpath)
      .withMainClass(Some("Main"))
      .withCompilerConfig(
        IncrementalBuildReport.defaultNativeConfig
          .withMode(Mode.debug)
          .withGranularBuild(true)
          .withLibraryExclusions(exclusions)
          .withEmitTextualIR(textualIR)
          .withDynamicLibraries(dynamic)
          .withSourceLevelDebuggingConfig(config =>
            if (debugInfo) config.enableAll else config
          )
      )
      .withLogger(Logger.nullLogger)
    val result =
      try
        Right(Scope { implicit in =>
          Await.result(Build.build(config), Duration.Inf)
        })
      catch { case ex: Throwable => Left(ex) }
    config -> result
  }

  // The manifest of the unit made of lib.jar
  private def libraryManifest(config: Config): UnitManifest = {
    val manifests = Files
      .list(config.workDir.resolve("units"))
      .toArray
      .toSeq
      .map(_.asInstanceOf[Path].resolve("unit.exports"))
      .filter(Files.exists(_))
      .map(path =>
        UnitManifest.parse(
          new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        )
      )
    manifests
      .find(_.defined.exists(_.top.id == "lib.Api"))
      .getOrElse(fail("No unit for lib.jar").asInstanceOf[UnitManifest])
  }

  private def member(manifest: UnitManifest, name: String): Seq[nir.Global] =
    (manifest.defined ++ manifest.excluded.keySet).toSeq.filter { global =>
      global.top.id == "lib.Api" && global.mangle.contains(name)
    }

  private val usesApi =
    """object Main {
      |  def main(args: Array[String]): Unit = {
      |    val api = new lib.Api
      |    println(api.answer() + api.inlined())
      |  }
      |}""".stripMargin

  @Test def exportsPublicMembersAndInlinedPrivates(): Unit = withDir { dir =>
    val (config, result) = build(dir, usesApi)
    val binary = result.fold(throw _, identity)
    assertEquals("84", Process(binary.toString).!!.trim)

    val manifest = libraryManifest(config)
    def exported(name: String) =
      member(manifest, name).forall(manifest.exports.contains)
    def hidden(name: String) =
      member(manifest, name).forall(manifest.hidden.contains)
    assertTrue("public method", exported("answer"))
    assertTrue("private method", hidden("helper"))
    assertTrue(
      "private method of an inlined body",
      exported("inlinedHelper")
    )
    assertTrue(
      "class metadata",
      manifest.exports.exists(g =>
        g.top.id == "lib.Api" && g.mangle.endsWith("G4type")
      )
    )
  }

  @Test def leavesOutDefinitionsUsingMissingSymbols(): Unit = withDir { dir =>
    val (config, result) = build(dir, usesApi)
    assertTrue(result.isRight)
    val manifest = libraryManifest(config)
    val usesMissing = member(manifest, "usesMissing")
    val callsMissing = member(manifest, "callsMissing")
    def describe = manifest.serialize.linesIterator
      .filter(_.contains("lib.Api"))
      .mkString("\n")
    assertTrue(describe, usesMissing.nonEmpty && callsMissing.nonEmpty)
    assertTrue(describe, usesMissing.forall(manifest.excluded.contains))
    // Excluded for calling an excluded method
    assertTrue(
      describe,
      callsMissing.forall(name =>
        manifest.excluded.get(name).exists(_.contains("usesMissing"))
      )
    )
    assertTrue(
      describe,
      member(manifest, "virtualMissing").forall(manifest.excluded.contains)
    )
    assertTrue(
      describe,
      member(manifest, "callsVirtualMissing").forall(manifest.exports.contains)
    )
  }

  @Test def reachingExcludedDefinitionsFailsToLink(): Unit = withDir { dir =>
    val (_, result) = build(
      dir,
      """object Main {
        |  def main(args: Array[String]): Unit =
        |    println(new lib.Api().excludedByPattern())
        |}""".stripMargin,
      exclusions = Seq("lib.Api#excludedByPattern")
    )
    result match {
      case Left(ex: BuildException) =>
        assertTrue(ex.getMessage, ex.getMessage.contains("excludedByPattern"))
        assertTrue(ex.getMessage, ex.getMessage.contains("libraryExclusions"))
      case other => fail(s"Expected a link failure, got $other")
    }
  }

  @Test def linksLibrariesDynamically(): Unit = withDir { dir =>
    assumeFalse("Static only", scala.util.Properties.isWin)
    val (config, result) = build(dir, usesApi, dynamic = true)
    val binary = result.fold(throw _, identity)
    assertEquals("84", Process(binary.toString).!!.trim)
    val plan = Build.plan(config)
    val libraryDir = store.BuildCache.libraryDir(config)
    val libraries = new String(
      Files.readAllBytes(
        libraryDir.resolve("programs").resolve(plan.outputKey)
      ),
      StandardCharsets.UTF_8
    ).split('\n').toSeq.map(libraryDir.resolve(_))
    // The runtime and lib.jar
    assertEquals(libraries.mkString(", "), 2, libraries.size)
    // The program holds no library code
    assertTrue(Files.size(binary) < libraries.map(Files.size(_)).max / 10)
    // Libraries are links to the blobs of the store
    libraries.foreach { library =>
      assertTrue(
        library.toString,
        Files.getAttribute(library, "unix:nlink").asInstanceOf[Int] > 1
      )
    }
    // Build tools may keep the program only while its libraries exist
    assertTrue(plan.restorable)
    Files.delete(libraries.head)
    assertFalse(plan.restorable)
  }

  // The unit made of lib.jar
  private def libraryUnitDir(config: Config): Path =
    Files
      .list(config.workDir.resolve("units"))
      .toArray
      .toSeq
      .map(_.asInstanceOf[Path])
      .find { unit =>
        val exports = unit.resolve("unit.exports")
        Files.exists(exports) &&
          new String(Files.readAllBytes(exports), StandardCharsets.UTF_8)
            .contains("lib.Api")
      }
      .getOrElse(fail("No unit for lib.jar").asInstanceOf[Path])

  @Test def unitsNameSourcesOfJarsByVirtualPaths(): Unit = withDir { dir =>
    val (config, result) =
      build(dir, usesApi, debugInfo = true, textualIR = true)
    result.fold(throw _, identity)
    val ir = Files
      .walk(libraryUnitDir(config).resolve("ir"))
      .toArray
      .toSeq
      .map(_.asInstanceOf[Path])
      .filter(_.toString.endsWith(".ll"))
      .map(path => new String(Files.readAllBytes(path), StandardCharsets.UTF_8))
      .mkString
    assertTrue(ir.contains("Api.scala"))
    // The same in every build directory and on every machine
    assertTrue(ir.contains(store.DiskStore.VirtualSourceRoot + "/"))
    assertFalse(ir.contains(dir.toString))
  }

  @Test def librariesComeWithTheirDebugInfo(): Unit = withDir { dir =>
    assumeFalse("Static only", scala.util.Properties.isWin)
    val (config, result) =
      build(dir, usesApi, dynamic = true, debugInfo = true)
    val binary = result.fold(throw _, identity)
    assertEquals("84", Process(binary.toString).!!.trim)
    val libraryDir = store.BuildCache.libraryDir(config)
    val libraries = new String(
      Files.readAllBytes(
        libraryDir
          .resolve("programs")
          .resolve(Build.plan(config).outputKey)
      ),
      StandardCharsets.UTF_8
    ).split('\n').toSeq.map(libraryDir.resolve(_))
    def contains(file: Path, text: String) =
      new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)
        .contains(text)
    libraries.foreach { library =>
      if (config.targetsMac) {
        // Linked out of the objects, which may be gone
        val dwarf = LLVM.dsymFiles(library).head
        LLVM
          .dsymFiles(library)
          .foreach(f => assertTrue(f.toString, Files.exists(f)))
        assertTrue(contains(dwarf, "__debug_info"))
        // lldb finds the sources of the virtual root in the store
        val remapping = Files
          .list(dwarf.getParent().getParent())
          .toArray
          .toSeq
          .map(_.asInstanceOf[Path])
          .filter(_.getFileName.toString.endsWith(".plist"))
        assertEquals(remapping.mkString(", "), 1, remapping.size)
        assertTrue(contains(remapping.head, store.DiskStore.VirtualSourceRoot))
      } else assertTrue(contains(library, ".debug_info"))
    }
  }
}
