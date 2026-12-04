import scala.scalanative.build.*

val benchScalaVersion = "3.10.0"

// Build mode of the Native binary, written by link.sh
def benchMode: Mode = {
  val f = file("mode.conf")
  val name = if (f.exists) IO.read(f).trim else "release-fast"
  Mode(name)
}

lazy val bench = projectMatrix
  .in(file("bench"))
  .enablePlugins(JmhPlugin)
  .settings(
    scalacOptions ++= Seq("-deprecation")
  )
  .jvmPlatform(Seq(benchScalaVersion))
  .nativePlatform(
    Seq(benchScalaVersion),
    settings = Seq(
      Compile / unmanagedSourceDirectories += (LocalRootProject / baseDirectory).value / "bench/native/src/main/scala",
      // The benchmark plugin links Jmh in release-full unless told otherwise
      Jmh / nativeConfig ~= {
        _.withMode(benchMode)
          .withLTO(LTO.none)
          .withGC(GC.immix)
          .withDump(file("dump.conf").exists) // NIR dumps next to the binary
      }
    )
  )
