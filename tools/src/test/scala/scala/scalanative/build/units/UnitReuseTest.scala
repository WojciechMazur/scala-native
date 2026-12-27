package scala.scalanative
package build
package units

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.jar.{JarEntry, JarOutputStream}

import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.Duration
import scala.sys.process._

import org.junit.Assert._
import org.junit.Assume.assumeFalse
import org.junit.Test

import scala.scalanative.buildinfo.ScalaNativeBuildInfo
import scala.scalanative.util.Scope

/* Which changes compile a library unit again, and which do not. The library
 * `lib` depends on `dep`, both on the runtime, and the program on all of them.
 */
class UnitReuseTest {
  import UnitReuseTest._

  private val dep =
    """package dep
      |trait Service { def name: String }
      |class Base { def hello: String = "base" }
      |class Fields { var first: Int = 1; var second: Long = 2L }
      |object Api {
      |  def body(): Int = 1
      |  @scala.scalanative.annotation.alwaysinline def inlined(): Int = 1
      |}
      |""".stripMargin

  private val lib =
    """package lib
      |class Child extends dep.Base
      |object Api {
      |  def sum(): Int = {
      |    val fields = new dep.Fields
      |    dep.Api.body() + dep.Api.inlined() + fields.first + fields.second.toInt
      |  }
      |  def hello(base: dep.Base): String = base.hello
      |  def services(): String = {
      |    val it = java.util.ServiceLoader.load(classOf[dep.Service]).iterator()
      |    var names = "services:"
      |    while (it.hasNext()) names += it.next().name
      |    names
      |  }
      |}
      |class Provider extends dep.Service { def name = "lib" }
      |""".stripMargin

  private val app =
    """object Main {
      |  class Overriding extends dep.Base { override def hello = "app" }
      |  def main(args: Array[String]): Unit = {
      |    println(lib.Api.sum())
      |    println(lib.Api.hello(new lib.Child) + lib.Api.hello(new Overriding))
      |  }
      |}""".stripMargin

  private val expected = Seq("5", "baseapp")

  private def initial = Project(dep, lib, app)

  @Test def unitsAreReused(): Unit = withBuilds { builds =>
    import builds._
    assertCompiled(initial, "dep", "lib")
    assertCompiled(initial)

    // A program of its own, using other settings of programs
    assertCompiled(
      initial.copy(
        app = app.replace("Main", "Other"),
        main = "Other",
        directory = "other",
        config = _.withBaseName("another")
          .withCheck(true)
          .withEmbedResources(true)
          .withServiceProviders(Map("unknown.Service" -> Seq("unknown.Impl")))
          .withMultithreading(true)
      )
    )
    // Libraries the unit does not depend on
    val unrelated = "package unrelated\nclass Uses extends dep.Base"
    assertCompiled(initial.copy(unrelated = unrelated), "unrelated")
    assertCompiled(initial.copy(unrelated = unrelated, unrelatedFirst = true))
    // Dependants do not depend on bodies
    assertCompiled(
      initial.copy(dep =
        dep.replace("def body(): Int = 1", "def body(): Int = 0 + 1.hashCode")
      ),
      "dep"
    )
  }

  @Test def changedDependenciesCompileUnitsAgain(): Unit = withBuilds {
    builds =>
      import builds._
      assertCompiled(initial, "dep", "lib")
      Seq(
        "inlined body" -> (
          "def inlined(): Int = 1",
          "def inlined(): Int = 0 + 1.hashCode"
        ),
        "new member" -> ("def body()", "def another(): Int = 2; def body()"),
        "field order" ->
          (
            "var first: Int = 1; var second: Long = 2L",
            "var second: Long = 2L; var first: Int = 1"
          ),
        "parent" -> ("class Base", "trait Parent; class Base extends Parent")
      ).foreach {
        case (what, (from, to)) =>
          assertTrue(what, dep.contains(from))
          assertCompiled(
            initial.copy(dep = dep.replace(from, to)),
            "dep",
            "lib"
          )
      }
  }

  // Dependants load a module without knowing its constructor
  @Test def changedModuleConstructorsAreRun(): Unit = withBuilds { builds =>
    val project = initial.copy(
      dep = dep + "object Constants { def value = 1 }\n",
      lib = lib.replace(
        "def sum(): Int = {",
        "def sum(): Int = { dep.Constants.value"
      )
    )
    builds.assertCompiled(project, "dep", "lib")
    builds.assertCompiled(
      project.copy(
        dep =
          dep + """object Constants { println("constructor"); def value = 1 }""",
        expected = "constructor" +: expected
      ),
      "dep"
    )
  }

  @Test def changedSettingsCompileUnitsAgain(): Unit = withBuilds { builds =>
    import builds._
    // Each setting compiles the runtime again, faster if not optimized
    val unoptimized = initial.copy(config = _.withOptimize(false))
    assertCompiled(unoptimized, "dep", "lib")
    Seq[NativeConfig => NativeConfig](
      _.withGC(GC.none),
      _.withLinktimeProperties(paddingWidth),
      // Without `checkFeatures` methods starting threads are kept, and throw
      _.withMultithreading(false).withCheckFeatures(false),
      _.withMultithreading(false),
      _.withOptimize(true)
    ).foreach { change =>
      val config = unoptimized.config.andThen(change)
      assertCompiled(initial.copy(config = config), "dep", "lib")
    }
  }

  @Test def librariesWithoutThreadsLinkDynamically(): Unit = {
    assumeFalse("Static only", scala.util.Properties.isWin)
    withBuilds { builds =>
      builds.assertCompiled(
        initial.copy(config =
          _.withDynamicLibraries(true)
            .withOptimize(false)
            .withMultithreading(false)
            .withCheckFeatures(false)
        ),
        "dep",
        "lib"
      )
    }
  }

  // Units are compiled at the same time, dependants wait for their dependencies
  @Test def failuresOfDependenciesAreReported(): Unit = withBuilds { builds =>
    def project(code: String) = initial.copy(
      native = Map(("dep", "dep.c") -> code),
      config = _.withOptimize(false)
    )
    val broken = builds.build(project("#error broken"))
    assertEquals(Set("dep"), broken.compiled)
    broken.result match {
      case Left(ex: BuildException) =>
        assertTrue(ex.getMessage, ex.getMessage.contains("dep.c"))
      case other => fail(s"Expected a failure, got $other")
    }
    builds.assertCompiled(project("int dep;"), "dep", "lib")
  }

  // The first entry of the classpath defining a class wins
  @Test def modulesOfTheBuildAreReused(): Unit = withBuilds { builds =>
    import builds._
    val modules = initial.copy(asModules = true)
    assertCompiled(modules, "dep", "lib")
    assertCompiled(modules.copy(app = app + "\nclass Edited"))
    assertCompiled(
      modules.copy(dep =
        dep.replace("def body(): Int = 1", "def body(): Int = 0 + 1.hashCode")
      ),
      "dep"
    )
    // A method classes of `lib` inherit
    assertCompiled(
      modules.copy(dep =
        dep.replace("class Base {", "class Base { def inherited = 1;")
      ),
      "dep",
      "lib"
    )
  }

  @Test def shadowedClassesAreNotCompiled(): Unit = withBuilds { builds =>
    import builds._
    assertCompiled(initial, "dep", "lib")
    // Depends on the unit whose class it replaces
    val shadowing =
      """package lib
        |class Child extends dep.Base { override def hello = "shadow" + Api.sum() }
        |""".stripMargin
    val project = initial.copy(
      unrelated = shadowing,
      unrelatedFirst = true,
      expected = Seq("5", "shadow5app")
    )
    assertCompiled(project, "unrelated", "lib")
  }

  // Neither library calls these methods of the classes of `lib`
  @Test def programsCallMethodsNoLibraryCalls(): Unit = withBuilds { builds =>
    val project = initial.copy(
      dep = dep.replace(
        "class Base {",
        """trait Greeter { def greet(n: Int): String; def twice(n: Int): String = greet(n) + greet(n) }
          |class Base { def inherited: String = "inherited"; """.stripMargin
      ),
      lib = lib.replace(
        "object Api {",
        """object Api {
          |  def greeter(prefix: String): dep.Greeter = n => prefix + n
          |  def arrays(): Array[AnyRef] = Array[Child](new Child).asInstanceOf[Array[AnyRef]]
          |""".stripMargin
      ),
      app =
        """object Main {
          |  def main(args: Array[String]): Unit = {
          |    val greeter = lib.Api.greeter("hi")
          |    println(greeter.greet(1) + greeter.twice(2) + (greeter.hashCode() == greeter.hashCode()))
          |    val base: dep.Base = new lib.Child
          |    println(base.inherited + base.equals(base) + base.toString.startsWith("lib.Child"))
          |    val arrays = lib.Api.arrays()
          |    println(arrays.getClass().getName() + arrays.clone().length)
          |    println(arrays.getClass() eq classOf[Array[lib.Child]])
          |  }
          |}""".stripMargin,
      expected = Seq(
        "hi1hi2hi2true",
        "inheritedtruetrue",
        "[Llib.Child;1",
        "true"
      )
    )
    builds.assertCompiled(project, "dep", "lib")
    if (!scala.util.Properties.isWin)
      builds.assertCompiled(
        project.copy(config = _.withDynamicLibraries(true)),
        "dep",
        "lib"
      )
  }

  @Test def providersOfLibraries(): Unit = withBuilds { builds =>
    import builds._
    val callsServices = initial.copy(
      app =
        """object Main {
          |  def main(args: Array[String]): Unit =
          |    println(lib.Api.services())
          |}
          |class AppProvider extends dep.Service { def name = "app" }
          |""".stripMargin,
      services = Map("lib" -> "lib.Provider", "app" -> "AppProvider"),
      expected = Seq("services:")
    )
    def enable(providers: String*) = (c: NativeConfig) =>
      c.withServiceProviders(Map("dep.Service" -> providers))
    assertCompiled(callsServices, "dep", "lib")
    assertCompiled(
      callsServices
        .copy(config = enable("lib.Provider"), expected = Seq("services:lib")),
      "lib"
    )
    // The library cannot refer to the program: no silently missing provider
    build(callsServices.copy(config = enable("AppProvider"))).result match {
      case Left(ex: BuildException) =>
        assertTrue(ex.getMessage, ex.getMessage.contains("services"))
      case other => fail(s"Expected a link failure, got $other")
    }
  }
}

object UnitReuseTest {
  private[units] val paddingWidth: Map[String, Any] =
    Map("scala.scalanative.meta.linktimeinfo.contendedPaddingWidth" -> 256)

  final case class Project(
      dep: String,
      lib: String,
      app: String,
      unrelated: String = "",
      unrelatedFirst: Boolean = false,
      main: String = "Main",
      directory: String = "build",
      services: Map[String, String] = Map.empty,
      // The dependencies are modules of the build, compiled to directories
      asModules: Boolean = false,
      // Native code by the module and the file
      native: Map[(String, String), String] = Map.empty,
      config: NativeConfig => NativeConfig = identity,
      expected: Seq[String] = Seq("5", "baseapp")
  )

  final case class Result(
      compiled: Set[String],
      result: Either[Throwable, Path]
  )

  private[units] def withBuilds(body: Builds => Unit): Unit = {
    val dir = Files.createTempDirectory("sn-unit-reuse-test")
    try body(new Builds(dir))
    finally IO.deleteRecursive(dir)
  }

  /** Builds of versions of a project, sharing the runtime with other tests. */
  final class Builds(dir: Path) {
    // Never compiled by an earlier run of the test
    private val salt = s"\nclass Salt { def salt = ${System.nanoTime()}L }\n"
    private var count = 0

    private val modules = mutable.Map.empty[(String, String), Path]

    // A module is compiled once, whatever version of `dep` it is used with
    private def classesOf(name: String, code: String, classpath: Seq[Path]) =
      modules.getOrElseUpdate(
        (name, code), {
          val module = dir.resolve(s"module-${modules.size}")
          val sources = Files.createDirectories(module.resolve("sources"))
          val classes = Files.createDirectories(module.resolve("classes"))
          IO.write(sources.resolve(s"$name.scala"), code)
          NIRCompiler.getCompiler(classes, classpath).compile(sources)
          classes
        }
      )

    def assertCompiled(project: Project, units: String*): Unit = {
      val Result(compiled, result) = build(project)
      val binary = result.fold(throw _, identity)
      assertEquals(
        project.expected.mkString("\n"),
        Process(binary.toString).!!.trim
      )
      assertEquals(s"units compiled, build $count", units.toSet, compiled)
    }

    def build(project: Project): Result = {
      count += 1
      val dep = classesOf("dep", project.dep + salt, Nil)
      val lib = classesOf("lib", project.lib + salt, Seq(dep))
      val unrelated =
        if (project.unrelated.isEmpty) None
        else Some(classesOf("unrelated", project.unrelated, Seq(dep, lib)))
      val app =
        classesOf("app", project.app, Seq(dep, lib) ++ unrelated)
      val jars = Files.createDirectories(dir.resolve(s"jars-$count"))
      project.native.foreach {
        case ((module, file), code) =>
          val classes = if (module == "dep") dep else lib
          IO.write(
            Files
              .createDirectories(classes.resolve("scala-native"))
              .resolve(file),
            code
          )
      }
      def jarOf(name: String, classes: Path) =
        if (project.asModules) classes
        else
          jar(classes, jars.resolve(s"$name.jar"), project.services.get(name))
      val runtime = ScalaNativeBuildInfo.nativeRuntimeClasspath
        .split(File.pathSeparator)
        .filter(_.nonEmpty)
        .map(Paths.get(_))
        .toSeq
      val libraries = runtime ++ Seq(jarOf("dep", dep), jarOf("lib", lib))
      val other = unrelated.map(jarOf("unrelated", _)).toSeq
      val classpath =
        if (project.unrelatedFirst) other ++ libraries
        else libraries ++ other
      project.services.get("app").foreach { provider =>
        val services = Files.createDirectories(app.resolve("META-INF/services"))
        IO.write(services.resolve("dep.Service"), provider)
      }
      def modulesByName(name: String): Option[String] =
        Map("dep" -> dep, "lib" -> lib).get(name).map(_.toString)
      val compiled = mutable.Set.empty[String]
      val logger = Logger(
        _ => (),
        _ => (),
        message => {
          if (message.startsWith("Reaching unit "))
            compiled.synchronized {
              compiled ++= Seq("dep", "lib", "unrelated")
                .filter { name =>
                  message.contains(s"$name.jar") ||
                  modulesByName(name).exists(message.contains(_))
                }
            }
        },
        _ => (),
        _ => ()
      )
      val config = Config.empty
        .withBaseDir(dir.resolve(project.directory))
        .withModuleName(project.directory)
        .withClassPath(classpath :+ app)
        .withModuleClassPath(if (project.asModules) Seq(app) else Nil)
        .withMainClass(Some(project.main))
        .withCompilerConfig(
          project.config(
            IncrementalBuildReport.defaultNativeConfig
              .withMode(Mode.debug)
              .withGranularBuild(true)
          )
        )
        .withLogger(logger)
      val result =
        try
          Right(Scope { implicit in =>
            Await.result(Build.build(config), Duration.Inf)
          })
        catch { case ex: Throwable => Left(ex) }
      Result(compiled.toSet, result)
    }
  }

  // The same classes give the same bytes
  private def jar(
      classes: Path,
      target: Path,
      provider: Option[String]
  ): Path = {
    val out = new JarOutputStream(Files.newOutputStream(target))
    def add(name: String, bytes: Array[Byte]): Unit = {
      val entry = new JarEntry(name)
      entry.setTime(0L)
      out.putNextEntry(entry)
      out.write(bytes)
      out.closeEntry()
    }
    try {
      provider.foreach { provider =>
        add(
          "META-INF/services/dep.Service",
          provider.getBytes(StandardCharsets.UTF_8)
        )
      }
      val stream = Files.walk(classes)
      try
        stream.sorted().forEach { file =>
          if (Files.isRegularFile(file))
            add(
              classes.relativize(file).toString.replace('\\', '/'),
              Files.readAllBytes(file)
            )
        }
      finally stream.close()
    } finally out.close()
    target
  }
}
