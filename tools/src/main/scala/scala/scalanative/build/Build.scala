package scala.scalanative
package build

import java.nio.file.attribute.FileTime
import java.nio.file.{FileVisitOption, Files, Path, Paths, StandardOpenOption}
import java.util.Optional
import java.util.concurrent.Executors

import scala.collection.immutable
import scala.concurrent._
import scala.concurrent.duration.Duration
import scala.util.{Properties, Success, Try}

import scala.scalanative.codegen.llvm.CodeGen.IRGenerators
import scala.scalanative.linker.ReachabilityAnalysis
import scala.scalanative.util.Scope

import ScalaNative._

/** Utility methods for building code using Scala Native. */
object Build {

  /** What a build of `config` depends on, computed without building: see
   *  [[BuildPlan#outputKey]]. Hashes the classpath, reusing the digests of
   *  files unchanged since an earlier plan or build in the same `workDir`.
   */
  def plan(config: Config): BuildPlan = {
    checkWorkdirExists(config)
    BuildPlan(config)
  }

  /** Run the complete Scala Native pipeline, LLVM optimizer and system linker,
   *  producing a native binary in the end, same as `build` method.
   *
   *  This method skips the whole build and link process if the input hasn't
   *  changed from the previous build, and the previous build artifact is
   *  available at Config#artifactPath.
   *
   *  @param config
   *    The configuration of the toolchain.
   *  @return
   *    [[Config#artifactPath]], the path to the resulting native binary.
   */
  def buildCached(
      config: Config
  )(implicit scope: Scope, ec: ExecutionContext): Future[Path] = {
    val checksumPath = config.workDir.resolve("build-checksum")

    // Executables whose libraries are missing link again
    def librariesPresent =
      !config.compilerConfig.useDynamicLibraries || plan(config).restorable

    if (Files.exists(config.artifactPath) &&
        IO.readFully(checksumPath).contains(checkSum(config).toString) &&
        librariesPresent) {
      config.logger.info(
        "Build skipped: No changes detected in build configuration and class path contents since last build."
      )
      Future.successful(config.artifactPath)
    } else {
      build(config).andThen {
        case Success(_) =>
          // Need to re-calculate the checksum because the content of `output` have changed.
          IO.write(
            path = checksumPath,
            content = checkSum(config).toString
          )
      }
    }
  }

  /** Run the complete Scala Native pipeline, LLVM optimizer and system linker,
   *  producing a native binary in the end, same as `build` method.
   *
   *  This method skips the whole build and link process if the input hasn't
   *  changed from the previous build, and the previous build artifact is
   *  available at Config#artifactPath.
   *
   *  This method would block infinitly long for the result of
   *  `Build.buildCached` executed using dedicated ExecutionContext
   *
   *  @param config
   *    The configuration of the toolchain.
   *  @return
   *    [[Config#artifactPath]], the path to the resulting native binary.
   */
  @throws(classOf[InterruptedException])
  @throws(classOf[BuildException])
  @throws(classOf[linker.LinkingException])
  def buildCachedAwait(config: Config)(implicit scope: Scope): Path = {
    await { implicit ec: ExecutionContext =>
      Build.buildCached(config)
    }(logTrace = config.logger.trace(_))
  }

  /** Run the complete Scala Native pipeline, LLVM optimizer and system linker,
   *  producing a native binary in the end.
   *
   *  For example, to produce a binary one needs a classpath, a working
   *  directory and a main class entry point:
   *
   *  {{{
   *  val classpath: Seq[Path] = ...
   *  val basedir: Path        = ...
   *  val main: String         = ...
   *  val logger: Logger       = ...
   *
   *  val clang    = Discover.clang()
   *  val clangpp  = Discover.clangpp()
   *  val linkopts = Discover.linkingOptions()
   *  val compopts = Discover.compileOptions()
   *
   *  val config =
   *    Config.empty
   *      .withCompilerConfig{
   *        NativeConfig.empty
   *        .withGC(GC.default)
   *        .withMode(Mode.default)
   *        .withMultithreading(enabled = false)
   *        .withClang(clang)
   *        .withClangPP(clangpp)
   *        .withLinkingOptions(linkopts)
   *        .withCompileOptions(compopts)
   *        .withLinkStubs(true)
   *      }
   *      .withMainClass(main)
   *      .withClassPath(classpath)
   *      .withBaseDir(basedir)
   *      .withModuleName(moduleName)
   *      .withTestConfig(false)
   *      .withLogger(logger)
   *
   *  Build.build(config)
   *  }}}
   *
   *  @param config
   *    The configuration of the toolchain.
   *  @return
   *    [[Config#artifactPath]], the path to the resulting native binary.
   */
  def build(
      config: Config
  )(implicit scope: Scope, ec: ExecutionContext): Future[Path] = {
    val initialConfig = config
    import config.logger
    logger.timeAsync("Total") {
      // called each time for clean or directory removal
      checkWorkdirExists(initialConfig)

      // validate Config
      var config = Validator.validate(initialConfig)
      config.logger.debug(config.toString())
      // Programs share the libraries compiled apart: these support threads
      // unless multithreading is disabled, whether a program uses them or not
      if (usesUnits(config) && config.compilerConfig.multithreading.isEmpty)
        config = config.withCompilerConfig(_.withMultithreading(true))
      Future(compileUnits(config))
        .flatMap(buildProgram(initialConfig, config, _))
        .map {
          case (finalConfig, artifact) =>
            dumpUserConfigHash(finalConfig)
            artifact
        }
    }
  }

  /** Builds the program using the libraries `compiledUnits`. Returns the config
   *  updated after linking.
   */
  private def buildProgram(
      initialConfig: Config,
      validatedConfig: Config,
      compiledUnits: Seq[units.CompiledUnit]
  )(implicit scope: Scope, ec: ExecutionContext): Future[(Config, Path)] = {
    var config = validatedConfig
    val libraries = compiledLibraries(compiledUnits)
    def linkNIRForEntries = ScalaNative.link(config, entries(config), libraries)

    linkNIRForEntries
      .flatMap { linkerResult =>
        val (updatedConfig, needsToReload) =
          postReachabilityAnalysisConfigUpdate(config, linkerResult)
        config = updatedConfig
        if (needsToReload) linkNIRForEntries
        else Future.successful(linkerResult)
      }
      .flatMap(optimize(config, _, libraries))
      .flatMap { programResult =>
        val linkerResult = withNativeCode(config, programResult, compiledUnits)
        ScalaNative
          .codegen(
            config,
            programResult,
            provided = compiledUnits.flatMap(_.manifest.defined).toSet,
            excluded = excludedDefinitions(compiledUnits)
          )
          .flatMap { irGenerators =>
            compile(config, linkerResult, irGenerators, compiledUnits)
          }
          .map { objects =>
            val linked = compiledUnits.filter(_.manifest.exports.nonEmpty)
            val libraries = linked.flatMap(_.library)
            if (libraries.nonEmpty) {
              val artifact =
                link(config, linkerResult, objects, libraries = libraries)
              // For build tools keeping the artifact, see BuildPlan. They
              // may leave sources, only found in debug information, out
              Seq(initialConfig, initialConfig.withSourcesClassPath(Nil))
                .map(config => plan(config))
                .map(plan => plan.outputKey -> plan)
                .toMap
                .values
                .foreach(_.recordLibraries(libraries))
              artifact
            } else {
              // Dependent units first, for linkers resolving in one pass
              val archives = linked.reverse.map(_.archive)
              val weakSymbols =
                compiledUnits.flatMap(_.manifest.externs).distinct
              link(config, linkerResult, objects, archives, weakSymbols)
            }
          }
          .map(artifact => postProcess(config, artifact))
      }
      .map(config -> _)
  }

  /** Compiles `generatedIR`, which is a sequence of LLVM IR files. */
  private def compile(
      config: Config,
      analysis: ReachabilityAnalysis.Result,
      irGenerators: Seq[Future[Path]],
      compiledUnits: Seq[units.CompiledUnit] = Nil
  )(implicit ec: ExecutionContext): Future[Seq[Path]] =
    config.logger.timeAsync("Compiling to native code") {
      Future.unit
        .flatMap(_ => compileAll(config, analysis, irGenerators, compiledUnits))
        // Fails once code generation has settled and saved its state
        .recoverWith {
          case failure =>
            Future
              .sequence(irGenerators.map(_.transform(Success(_))))
              .flatMap(_ => Future.failed(failure))
        }
    }

  private def compileAll(
      config: Config,
      analysis: ReachabilityAnalysis.Result,
      irGenerators: Seq[Future[Path]],
      compiledUnits: Seq[units.CompiledUnit]
  )(implicit ec: ExecutionContext): Future[Seq[Path]] = {
    val cache = store.BuildCache.open(config)
    // compile generated LLVM IR
    val configChanged = userConfigHasChanged(config)
    val compileGeneratedIR = Future
      .sequence {
        irGenerators.map(irGenerator =>
          irGenerator.flatMap { generatedIR =>
            val stored = cache.map { cache =>
              LLVM.StoredCompile(
                cache,
                inputs = cache.digest(generatedIR),
                root = config.workDir
              )
            }
            LLVM.compile(
              config,
              analysis,
              generatedIR,
              configChanged,
              Nil,
              stored
            )
          }
        )
      }

    /* Finds all the libraries on the classpath that contain native
     * code and then compiles them. Shared libraries of units hold their
     * native code, the executable registers its own sections.
     */
    val compileNativeLibs =
      findAndCompileNativeLibraries(
        config,
        analysis,
        cache,
        entry => compiledUnits.exists(_.holdsNativeCode(entry)),
        (config, entry) =>
          if (compiledUnits.isEmpty) config
          else units.UnitCompile.optimized(config, Seq(entry))
      ).map(_ ++ compiledUnits.flatMap(_.sections).headOption)

    Future
      .reduceLeft(
        immutable.Seq(compileGeneratedIR, compileNativeLibs)
      )(_ ++ _)
      .andThen { case _ => cache.foreach(_.close()) }
  }

  /** Links the given object files using the system's linker. */
  private def link(
      config: Config,
      analysis: ReachabilityAnalysis.Result,
      compiled: Seq[Path],
      archives: Seq[Path] = Nil,
      weakSymbols: Seq[String] = Nil,
      libraries: Seq[Path] = Nil
  ): Path = config.logger.time(
    s"Linking native code (${config.gc.name} gc, ${config.LTO.name} lto)"
  ) {
    LLVM.link(config, analysis, compiled, archives, weakSymbols, libraries)
  }

  /** Granular builds compile library units apart, see `units.UnitCompile`.
   *  Their definitions are then only declared by the program. Returns the
   *  compiled units, dependencies first.
   */
  private def compileUnits(
      config: Config
  )(implicit ec: ExecutionContext): Seq[units.CompiledUnit] =
    if (!usesUnits(config)) Nil
    else
      config.logger.time("Compiling library units") {
        val cache = store.BuildCache
          .open(config)
          .getOrElse(store.BuildCache.local(config.workDir, config.logger))
        try
          Scope { implicit scope =>
            val libraries = units.Libraries.open(config, cache)
            val loader = new linker.ClassLoader.FromDisk(libraries.map {
              case (_, library) => linker.ClassPath(library)
            })
            val partition = units.UnitPartitioner(libraries.map {
              case (entry, library) => entry -> library.index
            })
            units.UnitCompile
              .all(config, partition, loader, cache)
              .toSeq
              .sortBy(_._1)
              .map(_._2)
          }
        finally cache.close()
      }

  private def compiledLibraries(
      compiled: Seq[units.CompiledUnit]
  ): linker.CompiledLibraries =
    if (compiled.isEmpty) linker.CompiledLibraries.None
    else {
      val manifests = compiled.map(_.manifest)
      new linker.CompiledLibraries(
        classes = manifests.flatMap(_.classes).toSet,
        dynsigs = manifests.flatMap(_.dynsigs).toSet,
        enums = manifests.flatMap(_.enums).toSet,
        methodsOf = dynsig =>
          manifests.flatMap(_.methodsByDynsig.getOrElse(dynsig, Nil))
      )
    }

  /** Archives leave the native code of their libraries to the program, compiled
   *  for whatever the libraries use.
   */
  private def withNativeCode(
      config: Config,
      analysis: ReachabilityAnalysis.Result,
      compiled: Seq[units.CompiledUnit]
  ): ReachabilityAnalysis.Result = {
    val manifests = compiled.filter(_.library.isEmpty).map(_.manifest)
    if (manifests.isEmpty) analysis
    else
      analysis.withNativeCode(
        // Libraries of other platforms are left out, Scala externs being weak
        links = manifests
          .flatMap(_.links)
          .distinct
          .sorted
          .filter(LLVM.isLinkable(config, _)),
        linkCppRuntime = manifests.exists(_.linkCppRuntime),
        defines = manifests.flatMap(_.defines).distinct
      )
  }

  /** Definitions left out of `compiled` units, with the library and reason. */
  private def excludedDefinitions(
      compiled: Seq[units.CompiledUnit]
  ): Map[nir.Global, String] =
    compiled.flatMap { unit =>
      lazy val library = units.UnitCompile.describe(unit.unit)
      unit.manifest.excluded.map {
        case (name, reason) => name -> s"$library: $reason"
      }
    }.toMap

  private[build] def usesUnits(config: Config): Boolean = {
    val nativeConfig = config.compilerConfig
    nativeConfig.useGranularBuild && Discover.granularUnits() &&
      (config.targetsLinux || config.targetsMac) &&
      nativeConfig.buildTarget == BuildTarget.Application &&
      nativeConfig.lto == LTO.None
  }

  /** Based on reachability analysis check if config can be tuned for better
   *  performance
   */
  private def postReachabilityAnalysisConfigUpdate(
      config: Config,
      analysis: ReachabilityAnalysis.Result
  ): (Config, Boolean) = {
    var currentConfig = config
    var needsToReload = false

    // Each block can modify currentConfig stat,
    // modification should be lazy to not reconstruct object when not required
    locally { // disable unused mulithreading
      if (config.compilerConfig.multithreading.isEmpty) {
        // format: off
        val jlRunnable = nir.Global.Top("java.lang.Runnable")
        val jlThread = nir.Global.Top("java.lang.Thread")
        val jlThreadBuilder = nir.Global.Top("java.lang.Thread$Builder")
        val jlThreadBuildersOfPlatform = nir.Global.Top("java.lang.ThreadBuilders$PlatformThreadBuilder")

        val jlThreadStart = jlThread.member(nir.Sig.Method("start", Seq(nir.Type.Unit)))
        val jlThreadBuilderStart = jlThreadBuilder.member(nir.Sig.Method("start", Seq(jlRunnable, jlThread).map(nir.Type.Ref(_))))
        val jlThreadBuildersOfPlatformStart = jlThreadBuildersOfPlatform.member(nir.Sig.Method("start", Seq(jlRunnable, jlThread).map(nir.Type.Ref(_))))
        val usesSystemThreads =
          analysis.infos.get(jlThreadBuildersOfPlatformStart).isDefined ||
          analysis.infos.get(jlThreadBuilderStart).isDefined ||
          analysis.infos.get(jlThreadStart).isDefined
        // format: on
        if (!usesSystemThreads) {
          config.logger.info(
            "Multithreading was not explicitly enabled - initial class loading has not detected any usage of system threads. " +
              "Multithreading support will be disabled to improve performance."
          )
          currentConfig = currentConfig.withCompilerConfig(
            _.withMultithreading(false)
          )
          needsToReload = true
        }
      }
    }
    currentConfig -> needsToReload
  }

  /** Links the DWARF debug information found in the object files. */
  private def postProcess(config: Config, artifact: Path): Path =
    config.logger.time("Postprocessing") {
      if (config.targetsApple && config.compilerConfig.sourceLevelDebuggingConfig.generateFunctionSourcePositions) {
        LLVM.dsymutil(config, artifact)
        // Code compiled through the store names sources by virtual paths
        if (usesUnits(config))
          store.BuildCache
            .open(config)
            .flatMap(_.sourcesRoot)
            .foreach(LLVM.writeSourceRemapping(artifact, _))
      }
      artifact
    }

  /** Settings built into the program that come from the environment of the
   *  build or from internal switches, not from the config.
   */
  private[build] def ambientSettings(config: Config): Product = (
    GarbageCollectorConfig.Settings.resolve(config.compilerConfig).values,
    Discover.compactUnwindOptOut,
    scalanative.codegen.ClassReference.switches
  )

  /** Returns a checksum of a compilation pipeline with the given `config`. */
  private def checkSum(config: Config): Int = {
    // skip the whole nativeLink process if the followings are unchanged since the previous build
    // - build configuration
    // - class paths' mtime
    // - the output native binary ('s mtime)
    // Since the NIR code is shipped in jars, we should be able to detect the changes in NIRs.
    // One thing we miss is, we cannot detect changes in c libraries somewhere in `/usr/lib`.
    // - settings of the garbage collector and unwind info in the environment of the build
    // - the toolchain version
    // - the internal switches of the object header layout; the target is in the config
    (
      nir.Versions.current,
      config,
      ambientSettings(config),
      config.classPath.map(getLastModifiedChild(_)),
      getLastModified(config.artifactPath)
    ).hashCode()
  }

  /** Finds and compiles native libaries.
   *
   *  @param config
   *    the compiler configuration
   *  @param analysis
   *    the result from the linker
   *  @param cache
   *    the build cache to compile through, if any
   *  @param configOf
   *    the configuration to compile the native code of a library with
   *  @return
   *    the paths to the compiled objects
   */
  private[scala] def findAndCompileNativeLibraries(
      config: Config,
      analysis: ReachabilityAnalysis.Result,
      cache: Option[store.BuildCache] = None,
      compiledApart: Path => Boolean = _ => false,
      configOf: (Config, Path) => Config = (config, _) => config
  )(implicit ec: ExecutionContext): Future[Seq[Path]] = {
    import NativeLib.{findNativeLibs, compileNativeLibrary}
    Future
      .traverse(
        findNativeLibs(config).filterNot(lib => compiledApart(lib.src))
      )(lib =>
        compileNativeLibrary(configOf(config, lib.src), analysis, lib, cache)
      )
      .map(_.flatten)
  }

  /** Creates a directory at `config.workDir` if one doesn't exist. */
  private def checkWorkdirExists(config: Config): Unit = {
    val workDir = config.workDir
    if (Files.notExists(workDir)) {
      Files.createDirectories(workDir)
    }
  }

  /** Returns the last time the file at `path` was modified, or the epoch
   *  (1970-01-01T00:00:00Z) if such a file doesn't exist.
   */
  private def getLastModified(path: Path): FileTime =
    if (Files.exists(path))
      Try(Files.getLastModifiedTime(path)).getOrElse(FileTime.fromMillis(0L))
    else FileTime.fromMillis(0L)

  /** Returns the last time a file rooted at `path` was modified.
   *
   *  `path` is the root of a file tree, expanding symbolic links. The result is
   *  the most recent value returned by `getLastModified` a node of this tree or
   *  `empty` if there is no file at `path`.
   */
  private def getLastModifiedChild(path: Path): Optional[FileTime] =
    if (Files.exists(path))
      Files
        .walk(path, FileVisitOption.FOLLOW_LINKS)
        .map[FileTime](getLastModified(_))
        .max(_.compareTo(_))
    else Optional.empty()

  private[scalanative] final val userConfigHashFile = "userConfigHash"

  /* Includes the settings of the garbage collector and unwind info taken from
   * the environment of the build, which are built into the program like the
   * ones of the config, the toolchain version, whose code generation may
   * differ for the same definitions, and the object header layout.
   */
  private def userConfigHash(config: Config): String = (
    nir.Versions.current,
    config.compilerConfig,
    ambientSettings(config)
  ).##.toString()

  private[scalanative] def userConfigHasChanged(config: Config): Boolean =
    IO.readFully(config.workDir.resolve(userConfigHashFile))
      .forall(_.trim() != userConfigHash(config))

  private[scalanative] def dumpUserConfigHash(config: Config): Unit =
    IO.write(
      path = config.workDir.resolve(userConfigHashFile),
      content = userConfigHash(config)
    )

  private def await[T](
      task: ExecutionContext => Future[T]
  )(logTrace: Throwable => Unit): T = {
    // Fatal errors, e.g. StackOverflowErrors are not propagated by Futures
    // Use a helper promise to get notified about the underlying problem
    val promise = Promise[T]()
    val executor = Executors.newFixedThreadPool(
      Runtime.getRuntime().availableProcessors(),
      (task: Runnable) => {
        val thread = BuildThreads.newThread(task)
        val defaultExceptionHandler = thread.getUncaughtExceptionHandler()
        thread.setUncaughtExceptionHandler { (thread: Thread, ex: Throwable) =>
          promise.tryFailure(ex)
          ex match {
            case _: InterruptedException => logTrace(ex)
            case _ => defaultExceptionHandler.uncaughtException(thread, ex)
          }
        }
        thread
      }
    )
    implicit val ec: ExecutionContext =
      ExecutionContext.fromExecutor(executor, logTrace(_))

    // Schedule the task and record completion
    task(ec).onComplete(promise.complete)
    try Await.result(promise.future, Duration.Inf)
    finally executor.shutdown()
  }
}
