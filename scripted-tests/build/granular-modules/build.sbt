import scala.scalanative.build._

ThisBuild / scalaVersion := sys.props("scala.version")

// A build cache of the test only
def buildCache(base: File): File = base / "build-cache"
Global / onLoad := {
  val dir = buildCache((ThisBuild / baseDirectory).value)
  System.setProperty("scala.scalanative.cache.dir", dir.getAbsolutePath)
  (Global / onLoad).value
}

lazy val core = project.enablePlugins(ScalaNativePlugin)
lazy val middle = project.enablePlugins(ScalaNativePlugin).dependsOn(core)
lazy val app = project
  .enablePlugins(ScalaNativePlugin)
  .dependsOn(middle)
  .settings(
    nativeConfig ~= (_.withGranularBuild(true).withDynamicLibraries(true))
  )

// Every version of a library unit is a shared library of the cache, linked again
// with new versions of its dependencies. Platforms linking statically have none
lazy val checkLibraries =
  inputKey[Unit]("Check how many shared libraries were linked so far")
checkLibraries := {
  val expected = Def.spaceDelimited().parsed.head.toInt
  val libraries =
    Option((buildCache((ThisBuild / baseDirectory).value) / "lib").listFiles())
      .fold(Seq.empty[String])(_.toSeq.filter(_.isFile).map(_.getName).sorted)
  assert(
    libraries.isEmpty || libraries.size == expected,
    s"expected $expected libraries, found ${libraries.mkString(", ")}"
  )
}
