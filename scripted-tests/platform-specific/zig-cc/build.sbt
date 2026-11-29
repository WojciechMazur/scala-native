import scala.sys.process._

enablePlugins(ScalaNativePlugin)

scalaVersion := {
  val scalaVersion = System.getProperty("scala.version")
  if (scalaVersion == null)
    throw new RuntimeException(
      """|The system property 'scala.version' is not defined.
         |Specify this property using the scriptedLaunchOpts -D.""".stripMargin
    )
  else scalaVersion
}

// #5465: `zig cc` as the C compiler driver links without the C++ runtime,
// so C objects must not require an unwinder personality (__gcc_personality_v0)
nativeConfig := {
  val c = nativeConfig.value
  val log = streams.value.log
  val zigAvailable = scala.util.Try("zig version".!!).isSuccess
  if (!zigAvailable) {
    if (sys.env.contains("SCALANATIVE_REQUIRE_ZIG"))
      throw new RuntimeException("zig not found on PATH")
    log.warn("zig not found on PATH, using the default toolchain")
    c
  } else {
    val cc = baseDirectory.value / "zig-cc"
    val cxx = baseDirectory.value / "zig-c++"
    Seq(cc, cxx).foreach(_.setExecutable(true))
    c.withClang(cc.toPath).withClangPP(cxx.toPath)
  }
}
