package scala.scalanative
package build
package units

import org.junit.Assert._
import org.junit.Test

/* What a program knows of libraries compiled apart: their signatures, not what
 * their code does. The library `lib` depends on `dep`, the library `unrelated`
 * is unknown to `lib`.
 */
class ProgramLinkTest {
  import UnitReuseTest._

  private val noLibrary = "package lib\nclass Unused"

  private def check(project: Project): Unit = withBuilds { builds =>
    def run(project: Project) = {
      val binary = builds.build(project).result.fold(throw _, identity)
      assertEquals(
        project.expected.mkString("\n"),
        scala.sys.process.Process(binary.toString).!!.trim
      )
    }
    run(project)
    if (!scala.util.Properties.isWin)
      run(project.copy(config = project.config(_).withDynamicLibraries(true)))
    // Relinked after the optimizer has seen more of the program
    run(project.copy(config = project.config(_).withMode(Mode.releaseFast)))
  }

  private def main(body: String, definitions: String = "") =
    s"""object Main {
       |  $definitions
       |  def main(args: Array[String]): Unit = {
       |    $body
       |  }
       |}""".stripMargin

  @Test def librariesCallMethodsOfProgramClasses(): Unit = check(
    Project(
      dep =
        """package dep
          |trait Named {
          |  def name: String
          |  def prefix: String = "default"
          |}
          |abstract class Base { def id: Int = 1; def next: Int }
          |""".stripMargin,
      lib =
        """package lib
          |object Api {
          |  def show(any: Any): String = any match {
          |    case base: dep.Base =>
          |      val named = base.asInstanceOf[dep.Named]
          |      named.prefix + named.name + base.id + base.next + base.toString
          |    case _ => "other"
          |  }
          |}""".stripMargin,
      app = main(
        "println(lib.Api.show(new App)); println(lib.Api.show(this))",
        """class Middle extends dep.Base { def next = 2 }
          |class App extends Middle with dep.Named {
          |  def name = "app"
          |  override def toString = "!"
          |}""".stripMargin
      ),
      expected = Seq("defaultapp12!", "other")
    )
  )

  @Test def librariesHaveUnknownSubclasses(): Unit = check(
    Project(
      dep =
        """package dep
          |class Base { def hello: String = "base" }
          |trait Shape { def area: Int }
          |""".stripMargin,
      lib =
        """package lib
          |private class Hidden extends dep.Base with dep.Shape {
          |  override def hello = "hidden"
          |  def area = 3
          |}
          |object Api {
          |  def base: dep.Base = new Hidden
          |  def shape: dep.Shape = new Hidden
          |}""".stripMargin,
      app = main(
        """val base = lib.Api.base
          |println(base.hello + (base.getClass eq classOf[dep.Base]))
          |println(base.isInstanceOf[dep.Shape])
          |println(lib.Api.shape.area)
          |println(new dep.Base().hello)""".stripMargin
      ),
      expected = Seq("hiddenfalse", "true", "3", "base")
    )
  )

  // The optimizer of `dep` and `lib` knows no subtype of theirs
  @Test def programsExtendClassesWithoutSubclasses(): Unit = check(
    Project(
      dep =
        """package dep
          |class Shape {
          |  def sides: Int = 0
          |  def describe(): String = "shape" + sides
          |}
          |trait Visitor { def visit(shape: Shape): String }
          |object Shapes {
          |  val default = new Shape
          |  def kind(shape: Shape): String =
          |    if (shape.getClass == classOf[Shape]) "exact" else "subclass"
          |  def twice(shape: Shape): Int = shape.sides + shape.sides
          |  def isShape(any: AnyRef): Boolean = any.isInstanceOf[Shape]
          |}""".stripMargin,
      lib =
        """package lib
          |class OnlyVisitor extends dep.Visitor {
          |  def visit(shape: dep.Shape) = shape.describe()
          |}
          |object Api {
          |  def run(shape: dep.Shape, visitor: dep.Visitor): String =
          |    visitor.visit(shape) + dep.Shapes.twice(shape) +
          |      dep.Shapes.kind(shape) + dep.Shapes.isShape(shape) +
          |      isOnly(visitor)
          |  def isOnly(any: AnyRef): Boolean = any.isInstanceOf[OnlyVisitor]
          |}""".stripMargin,
      app = main(
        """println(lib.Api.run(new Square, new Loud))
          |println(lib.Api.run(dep.Shapes.default, new lib.OnlyVisitor))
          |println(lib.Api.run(new dep.Shape, new Quiet))""".stripMargin,
        """class Square extends dep.Shape { override def sides = 4 }
          |class Quiet extends lib.OnlyVisitor {
          |  override def visit(shape: dep.Shape) = "quiet"
          |}
          |class Loud extends dep.Visitor {
          |  def visit(shape: dep.Shape) = shape.describe() + "!"
          |}""".stripMargin
      ),
      expected = Seq(
        "shape4!8subclasstruefalse",
        "shape00exacttruetrue",
        "quiet0exacttruetrue"
      )
    )
  )

  // Every subtype of the types of a program is known, unlike those of libraries
  @Test def typesOfPrograms(): Unit = check(
    Project(
      dep =
        """package dep
          |trait Marker
          |class Base { def id: Int = 1 }""".stripMargin,
      lib =
        """package lib
          |object Api {
          |  def isMarked(any: Any): Boolean = any.isInstanceOf[dep.Marker]
          |  def id(base: dep.Base): Int = base.id
          |}""".stripMargin,
      app = main(
        """val shapes = Seq[Shape](new Circle, new Square, new Cube, Unit1)
          |println(shapes.map(_.area).mkString(","))
          |println(shapes.map(_.name).mkString(","))
          |println(shapes.map {
          |  case s: Solid  => "solid" + s.faces
          |  case s: Square => "square" + s.id
          |  case _: Shape  => "shape"
          |}.mkString(","))
          |println(shapes.map(lib.Api.isMarked(_)).mkString(","))
          |println(shapes.collect { case b: dep.Base => lib.Api.id(b) }.sum)
          |val arrays = Array[Shape](new Cube, new Cube)
          |println("" + arrays.isInstanceOf[Array[Shape]] + " " + arrays.map(_.area).sum)
          |""".stripMargin,
        """trait Shape { def area: Int; def name: String = "shape" }
          |trait Solid extends Shape { def faces: Int }
          |class Circle extends Shape { def area = 3 }
          |class Square extends dep.Base with Shape with dep.Marker {
          |  def area = 4
          |  override def id = 2
          |}
          |final class Cube extends Square with Solid {
          |  override def name = "cube"
          |  def faces = 6
          |}
          |object Unit1 extends Shape { def area = 1 }""".stripMargin
      ),
      expected = Seq(
        "3,4,4,1",
        "shape,shape,cube,shape",
        "shape,square2,solid6,shape",
        "false,true,true,false",
        "4",
        "true 8"
      )
    )
  )

  @Test def constructorsOfLibraryModulesAreRun(): Unit = check(
    Project(
      dep =
        """package dep
          |object Log { var lines: String = "" }
          |object Effect { Log.lines += "effect" }
          |""".stripMargin,
      lib = noLibrary,
      app = main("val unused = dep.Effect; println(dep.Log.lines)"),
      expected = Seq("effect")
    )
  )

  @Test def structuralCallsReachAnyLibrary(): Unit = check(
    Project(
      dep =
        """package dep
          |import scala.language.reflectiveCalls
          |object Api {
          |  def close(any: Any): String =
          |    any.asInstanceOf[{ def closeIt(how: String): String }].closeIt("by ")
          |}""".stripMargin,
      lib =
        "package lib\nclass Closed { def closeIt(how: String) = how + \"lib\" }",
      unrelated =
        """package unrelated
          |private class Inherits extends lib.Closed
          |private class Overrides extends lib.Closed {
          |  override def closeIt(how: String) = how + "unrelated"
          |}
          |object Api {
          |  def inherits: Any = new Inherits
          |  def overrides: Any = new Overrides
          |}""".stripMargin,
      app = main(
        """println(dep.Api.close(new App))
          |println(dep.Api.close(unrelated.Api.inherits))
          |println(dep.Api.close(unrelated.Api.overrides))
          |try println(dep.Api.close("none"))
          |catch { case ex: NoSuchMethodException => println("no method") }
          |""".stripMargin,
        "class App { def closeIt(how: String) = how + \"app\" }"
      ),
      expected = Seq("by app", "by lib", "by unrelated", "no method")
    )
  )

  // More superclasses than the lineage of a class holds in place
  @Test def structuralCallsOnDeepHierarchies(): Unit = {
    val depth = 20
    val classes = (1 to depth)
      .map(i => s"private[unrelated] class C$i extends C${i - 1}")
      .mkString("\n")
    check(
      Project(
        dep =
          """package dep
            |import scala.language.reflectiveCalls
            |object Api {
            |  def call(any: Any): String =
            |    try any.asInstanceOf[{ def deep(): String }].deep()
            |    catch { case ex: NoSuchMethodException => "no method" }
            |}""".stripMargin,
        lib = noLibrary,
        unrelated =
          s"""package unrelated
             |class C0
             |$classes
             |private[unrelated] class First extends lib.Unused {
             |  def deep() = "first"
             |}
             |${(1 to depth)
              .map(i =>
                s"private[unrelated] class D$i extends ${if (i == 1) "First"
                  else s"D${i - 1}"}"
              )
              .mkString("\n")}
             |object Api {
             |  def without: Any = new C$depth
             |  def inherits: Any = new D$depth
             |}""".stripMargin,
        app = main(
          """println(dep.Api.call(unrelated.Api.inherits))
            |println(dep.Api.call(unrelated.Api.without))""".stripMargin
        ),
        expected = Seq("first", "no method")
      )
    )
  }

  @Test def paddedFieldsOfLibraries(): Unit = check(
    Project(
      dep =
        """package dep
          |import scala.scalanative.annotation.align
          |class Padded {
          |  @align() var first: Long = 1L
          |  @align() var second: Long = 2L
          |}
          |object Api {
          |  def sum(padded: Padded): Long = padded.first + padded.second
          |  def create(): Padded = new Padded
          |}""".stripMargin,
      lib = noLibrary,
      app = main(
        """val app = new App
          |app.second = 10L
          |println(dep.Api.sum(app) + app.own)
          |val created = dep.Api.create()
          |created.first = 5L
          |println(dep.Api.sum(created))""".stripMargin,
        "class App extends dep.Padded { var own: Long = 100L }"
      ),
      config = _.withLinktimeProperties(
        Map(
          "scala.scalanative.meta.linktimeinfo.contendedPaddingWidth" -> 256
        )
      ),
      expected = Seq("111", "7")
    )
  )

  @Test def enumsOfLibraries(): Unit = check(
    Project(
      dep =
        """package dep
          |object Api {
          |  def constants(cls: Class[_]): Int = cls.getEnumConstants.length
          |}""".stripMargin,
      lib = noLibrary,
      app = main(
        "println(dep.Api.constants(classOf[java.util.concurrent.TimeUnit]))"
      ),
      expected = Seq("7")
    )
  )

  @Test def inheritedExcludedMethods(): Unit = {
    val project = Project(
      dep =
        """package dep
          |class Base { def excluded: Int = 1; def included: Int = 2 }
          |""".stripMargin,
      lib = noLibrary,
      app = main("println(new App().included)", "class App extends dep.Base"),
      config = _.withLibraryExclusions(Seq("dep.Base#excluded")),
      expected = Seq("2")
    )
    withBuilds { builds =>
      builds.assertCompiled(project, "dep", "lib")
      val calling = project.copy(app =
        main("println(new App().excluded)", "class App extends dep.Base")
      )
      builds.build(calling).result match {
        case Left(ex: BuildException) =>
          assertTrue(ex.getMessage, ex.getMessage.contains("dep.jar"))
        case other => fail(s"Expected a link failure, got $other")
      }
    }
  }

  // Only the bodies of `dep` tell what its native code needs
  @Test def nativeCodeOfLibraries(): Unit = check(
    Project(
      dep =
        """package dep
          |import scala.scalanative.unsafe._
          |@extern @define("DEP_NATIVE_CODE") @link("m") object ffi {
          |  def dep_native_code(): CInt = extern
          |  def j0(x: CDouble): CDouble = extern
          |}
          |object Api {
          |  def native(): Int = ffi.dep_native_code()
          |  def bessel(): Boolean = ffi.j0(0.0) == 1.0
          |}""".stripMargin,
      lib = noLibrary,
      native = Map(
        ("dep", "dep.c") ->
          """#ifdef DEP_NATIVE_CODE
            |int dep_native_code(void) { return 42; }
            |#endif
            |""".stripMargin
      ),
      app = main("println(dep.Api.native()); println(dep.Api.bessel())"),
      expected = Seq("42", "true")
    )
  )
}
