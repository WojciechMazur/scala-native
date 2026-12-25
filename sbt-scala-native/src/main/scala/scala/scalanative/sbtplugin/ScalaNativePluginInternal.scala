package scala.scalanative
package sbtplugin

import sbt.Keys.*
import sbt.complete.DefaultParsers._
import sbt.librarymanagement.LibraryManagementCodec.{given, *}
import sbt.librarymanagement.{
  DependencyResolution, UnresolvedWarningConfiguration, UpdateConfiguration
}
import sbt.{given, *}

import java.lang.Runtime
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic._
import java.util.concurrent.locks.ReentrantLock

import scala.annotation.{nowarn, tailrec}
import scala.concurrent.*
import scala.concurrent.duration.Duration
import scala.sys.process.Process

import scala.scalanative.build.*
import scala.scalanative.linker.LinkingException
import scala.scalanative.sbtplugin.PluginCompat.{*, given}
import scala.scalanative.sbtplugin.ScalaNativePlugin.autoImport.{
  ScalaNativeCrossVersion => _, _
}
import scala.scalanative.sbtplugin.Utilities._
import scala.scalanative.testinterface.TargetRunner
import scala.scalanative.testinterface.adapter.TestAdapter
import scala.scalanative.util.Scope

import sjsonnew.BasicJsonProtocol.{*, given}
import sjsonnew.JsonFormat
import xsbti.FileConverter

/** ScalaNativePlugin delegates to this object
 *
 *  Note: All logic should be in the Config, NativeConfig, or the build itself.
 *  Logic should not be in this plugin (sbt) to avoid logic duplication in other
 *  downstream build tools like Mill and scala-cli.
 *
 *  Call order on load:
 *    - scalaNativeProjectSettings
 *    - scalaNativeBaseSettings
 *    - scalaNativeCompileSettings
 *    - scalaNativeTestSettings
 *    - scalaNativeGlobalSettings
 *    - scalaNativeConfigSettings -> 6 times for each project, Scala versions
 *      (currently 3), and test true and false for each
 */
object ScalaNativePluginInternal {
  private final val MinimumSupportedJDK = 8
  private final val WarnOnJDKOlderThan = 17

  @deprecated("Deprecated for removal in favor of internal logging", "0.5.12")
  val nativeWarnOldJVM =
    taskKey[Unit]("Report if using unsupported or deprecated JVM version")

  lazy val scalaNativeDependencySettings: Seq[Setting[?]] = {
    val nativeStandardLibraries =
      Seq("nativelib", "clib", "posixlib", "windowslib", "javalib", "auxlib")

    Seq(
      libraryDependencies ++= {
        val org = nativeOrgName
        val ver = nativeVersion
        val scalalib = CrossVersion.partialVersion(scalaVersion.value) match {
          case Some((2, _)) => "scalalib"
          case Some((3, _)) => "scala3lib"
          case _ => throw new RuntimeException("Unsupported Scala Version")
        }
        val runtimeDependencies = Seq(
          org %% "test-interface" % ver % Test,
          org %% scalalib % scalalibVersion(scalaVersion.value, ver)
        ) ++ nativeStandardLibraries.map(org %% _ % ver)

        Seq(
          PluginCompat.crossJVM(
            compilerPlugin(org % "nscplugin" % ver).cross(CrossVersion.full)
          )
        ) ++ runtimeDependencies.map(PluginCompat.crossScalaNative)
      },
      excludeDependencies ++= {
        // Exclude cross published version dependencies leading to conflicts in Scala 3 vs 2.13
        // When using Scala 3 exclude Scala 2.13 standard native libraries,
        // when using Scala 2.13 exclude Scala 3 standard native libraries
        // Use full name, Maven style published artifacts cannot use artifact/cross version for exclusion rules
        (CrossVersion.partialVersion(scalaVersion.value) match {
          case Some((2, 13))    => Some("_3" -> Nil)
          case Some((3, minor)) =>
            val excludeScalalib = if (minor >= 8) Seq("scalalib") else Nil
            Some("_2.13" -> excludeScalalib)
          case _ => None
        }).fold(Seq.empty[ExclusionRule]) {
          case (scalaBinSuffix, excludeScalaLib) =>
            val suffix = "_" +
              ScalaNativeCrossVersion.scalaNativePrefix + scalaBinSuffix
            val exclRule = ExclusionRule(nativeOrgName)
            (nativeStandardLibraries ++ excludeScalaLib).map { lib =>
              exclRule.withName(lib + suffix)
            }
        }
      }
    )
  }

  lazy val scalaNativeBaseSettings: Seq[Setting[?]] =
    PluginCompat.sbtVersionBaseSettings

  /** Called by overridden method in plugin
   *
   *  A nativeConfig object is created to satisfy sbt scope: `Global /
   *  nativeConfig` otherwise we get errors in configSettings because
   *  nativeConfig does not exist.
   *
   *  @see
   *    [[ScalaNativePlugin#globalSettings]]
   */
  lazy val scalaNativeGlobalSettings: Seq[Setting[?]] = Seq(
    onLoad := {
      checkJVMVersion(sLog.value)
      onLoad.value
    },
    // Uncached: Discover reads the environment, which sbt 2 does not track.
    nativeConfig := Def.uncached {
      build.NativeConfig.empty
        .withClang(interceptBuildException(Discover.clang()))
        .withClangPP(interceptBuildException(Discover.clangpp()))
        .withCompileOptions(Discover.compileOptions())
        .withLinkingOptions(Discover.linkingOptions())
        .withLTO(Discover.LTO())
        .withGC(Discover.GC())
        .withMode(Discover.mode())
        .withOptimize(Discover.optimize())
        .withEmitTextualIR(Discover.emitTextualIR())
        .withGranularBuild(Discover.granularBuild())
        .withDynamicLibraries(Discover.dynamicLibraries())
    },
    ThisBuild / nativeConfig := (Global / nativeConfig).value,
    nativeWarnOldJVM := {
      val logger = streams.value.log
      checkJVMVersion(logger)
    }: @annotation.nowarn,
    onComplete := {
      val prev: () => Unit = onComplete.value
      () => {
        prev()
        testAdapters.getAndSet(Nil).foreach(_.close())
      }
    }
  )

  private def linkConfig(
      nativeConfig: NativeConfig,
      baseDir: Path,
      moduleName: String,
      mainClass: Option[String],
      testConfig: Boolean,
      classpath: Seq[Path],
      moduleClassPath: Seq[Path],
      sourcesClassPath: Seq[Path],
      nativeLogger: build.Logger
  ): build.Config =
    build.Config.empty
      .withLogger(nativeLogger)
      .withClassPath(classpath)
      .withModuleClassPath(moduleClassPath)
      .withSourcesClassPath(sourcesClassPath)
      .withBaseDir(baseDir)
      .withModuleName(moduleName)
      .withMainClass(mainClass)
      .withTestConfig(testConfig)
      .withCompilerConfig(nativeConfig)

  private def nativeLinkImpl(config: build.Config) =
    interceptBuildException {
      SharedScope { implicit sharedScope: Scope =>
        Build
          .buildCachedAwait(config)
          .toFile()
      }
    }

  /** Inputs of a link that sbt cannot see, such as the identity of the
   *  compilers, as `Build.plan` digests them. Read by the link task so that
   *  build tools caching tasks by their inputs link again when they change.
   */
  private lazy val nativeLinkOutputKey = taskKey[String](
    "Digest of the inputs of the native link, see scala.scalanative.build.BuildPlan"
  )

  private def nativeLinkOutputKeyTask(
      testConfig: Boolean,
      moduleSuffix: String,
      linkKey: TaskKey[FileRef]
  ): Def.Initialize[Task[String]] = Def.task {
    // Runs every time: the compilers can change without sbt noticing
    Def.uncached {
      implicit val conv: FileConverter = Keys.fileConverter.value
      val config = linkConfig(
        nativeConfig = (linkKey / nativeConfig).value,
        classpath = PluginCompat.toNioPaths(fullClasspath.value),
        moduleClassPath = PluginCompat.toNioPaths(exportedProducts.value),
        // Sources follow from the dependencies on the classpath
        sourcesClassPath = Nil,
        nativeLogger = streams.value.log.toLogger,
        mainClass = selectMainClass.value,
        baseDir = crossTarget.value.toPath(),
        testConfig = testConfig,
        moduleName = moduleName.value + moduleSuffix
      )
      if (PluginCompat.cachesTasks) interceptBuildException {
        val plan = Build.plan(config)
        // Executables whose libraries are missing link again
        if (plan.restorable) plan.outputKey
        else java.util.UUID.randomUUID().toString
      }
      else ""
    }
  }

  // see: https://github.com/scalameta/metals/blob/0176a491cd209a09852ab33f99fd7de639e8e2dd/metals/src/main/scala/scala/meta/internal/builds/BloopInstall.scala#L81
  private final val isGeneratingForIDE =
    sys.env.getOrElse("METALS_ENABLED", "false").toBoolean

  /** The link of `linkKey`, run by the link task when its inputs changed, see
   *  `PluginCompat.nativeLinkSettings`: only it may be cached.
   */
  private def nativeLinkRunTask(
      testConfig: Boolean,
      moduleSuffix: String,
      linkKey: TaskKey[FileRef]
  ): Def.Initialize[Task[() => java.nio.file.Path]] =
    Def.task {
      implicit val conv: FileConverter = Keys.fileConverter.value
      val sbtLogger = streams.value.log
      val nativeLogger = sbtLogger.toLogger
      val classpath = PluginCompat.toNioPaths(fullClasspath.value)
      val moduleClassPath = PluginCompat.toNioPaths(exportedProducts.value)
      val userConfig = (linkKey / nativeConfig).value
      val resolution = dependencyResolution.value
      val externalClasspath = externalDependencyClasspath.value
      val mainClass = selectMainClass.value
      val baseDir = crossTarget.value.toPath()
      val module = moduleName.value + moduleSuffix
      () => {
        val sourcesClassPath = resolveSourcesClassPath(
          userConfig,
          resolution,
          externalClasspath,
          sbtLogger
        )
        nativeLinkImpl(
          linkConfig(
            nativeConfig = userConfig,
            classpath = classpath,
            moduleClassPath = moduleClassPath,
            sourcesClassPath = sourcesClassPath,
            nativeLogger = nativeLogger,
            mainClass = mainClass,
            baseDir = baseDir,
            testConfig = testConfig,
            moduleName = module
          )
        ).toPath()
      }
    }

  /** Config settings are called for each project, for each Scala version, and
   *  for test and app configurations. The total with 3 Scala versions equals 6
   *  times per project.
   */
  def scalaNativeConfigSettings(testConfig: Boolean): Seq[Setting[?]] = Seq(
    nativeLink,
    nativeLinkReleaseFast,
    nativeLinkReleaseFull
  ).flatMap(
    PluginCompat.nativeLinkSettings(_, nativeLinkOutputKey, NativeTags.Link)
  ) ++ Seq(
    auxiliaryClassFiles := Def.uncached {
      auxiliaryClassFiles.value :+ NirAuxiliaryClassFiles
    },
    compile / scalacOptions ++= {
      implicit val conv: FileConverter = Keys.fileConverter.value
      // One option per directory, sbt resolves placeholders only in ':' or ',' separated parts
      if (isGeneratingForIDE) Nil
      else
        sourceDirectories.value.distinct.map(dir =>
          s"-P:scalanative:positionRelativizationPaths:${toScalacOptionPath(dir.toPath())}"
        )
    },
    nativeLink / nativeConfig := nativeConfig.value,
    nativeLinkReleaseFast / nativeConfig := nativeConfig.value
      .withMode(Mode.releaseFast),
    nativeLinkReleaseFull / nativeConfig := nativeConfig.value
      .withMode(Mode.releaseFull),
    nativeLink / nativeLinkOutputKey :=
      nativeLinkOutputKeyTask(testConfig, "", nativeLink).value,
    nativeLinkReleaseFast / nativeLinkOutputKey := nativeLinkOutputKeyTask(
      testConfig,
      "-release-fast",
      nativeLinkReleaseFast
    ).value,
    nativeLinkReleaseFull / nativeLinkOutputKey := nativeLinkOutputKeyTask(
      testConfig,
      "-release-full",
      nativeLinkReleaseFull
    ).value,
    nativeLinkReleaseFull / PluginCompat.nativeLinkRun := Def.uncached(
      nativeLinkRunTask(
        testConfig,
        "-release-full",
        nativeLinkReleaseFull
      ).value
    ),
    nativeLinkReleaseFast / PluginCompat.nativeLinkRun := Def.uncached(
      nativeLinkRunTask(
        testConfig,
        "-release-fast",
        nativeLinkReleaseFast
      ).value
    ),
    nativeLink / PluginCompat.nativeLinkRun := Def.uncached(
      nativeLinkRunTask(testConfig, "", nativeLink).value
    ),
    console := console
      .dependsOn(Def.task {
        streams.value.log.warn(
          "Scala REPL doesn't work with Scala Native. You " +
            "are running a JVM REPL. Native things won't work."
        )
      })
      .value,
    run := {
      implicit val conv: FileConverter = Keys.fileConverter.value
      val env = (run / envVars).value.toSeq
      val logger = streams.value.log
      val binary = toFile(nativeLink.value).getAbsolutePath
      val targetRunner = TargetRunner.fromEnv()
      val args = targetRunner ++: binary +: spaceDelimited("<arg>").parsed

      @volatile var pipeOutputThreads: List[Thread] = Nil

      logger.running(args)

      val message = try {
        val exitCode = {
          val proc =
            new ProcessBuilder(args*)

          env.foreach { case (k, v) => proc.environment().put(k, v) }

          val process = proc.start()

          /*
           * Comment copied from Scala.js:
           * https://github.com/scala-js/scala-js/blob/35c206173ad3b6626a8bd02b687690fcfba93c31/sbt-plugin/src/main/scala/org/scalajs/sbtplugin/ScalaJSPluginInternal.scala#L598-L603
           *
           * #4560 Explicitly redirect out/err to System.out/System.err, instead
           * of relying on `inheritOut` and `inheritErr`, so that streams
           * installed with `System.setOut` and `System.setErr` are always taken
           * into account. sbt installs such alternative outputs when it runs in
           * server mode.
           */
          val err = process.getErrorStream()
          val out = process.getInputStream()
          pipeOutputThreads = List(
            PipeOutputThread.start(err, System.err),
            PipeOutputThread.start(out, System.out)
          )

          process.waitFor()
        }

        if (exitCode == 0) None
        else Some("Nonzero exit code: " + exitCode)
      } finally {
        // always shutdown the output piping threads
        for (pipeOutputThread <- pipeOutputThreads)
          pipeOutputThread.join()
      }

      message.foreach(sys.error)
    },
    runMain := {
      throw new MessageOnlyException(
        "`runMain` is not supported in Scala Native"
      )
    }
  )

  lazy val scalaNativeCompileSettings: Seq[Setting[?]] = {
    scalaNativeConfigSettings(false)
  }

  lazy val scalaNativeTestSettings: Seq[Setting[?]] =
    scalaNativeConfigSettings(true) ++
      Seq(
        mainClass := Some("scala.scalanative.testinterface.TestMain"),
        nativeConfig ~= { _.withBuildTarget(build.BuildTarget.application) },
        loadedTestFrameworks := Def.uncached {
          implicit val conv: FileConverter = Keys.fileConverter.value
          val configName = configuration.value.name

          if (fork.value) {
            throw new MessageOnlyException(
              s"`$configName / test` tasks in a Scala Native project require $configName / fork := false`."
            )
          }

          val frameworks = testFrameworks.value
          val frameworkNames = frameworks.map(_.implClassNames.toList).toList

          val logger = streams.value.log.toLogger
          val testBinary = toFile(nativeLink.value)
          val envVars = (test / Keys.envVars).value

          val config = TestAdapter
            .Config()
            .withBinaryFile(testBinary)
            .withEnvVars(envVars)
            .withLogger(logger)

          val adapter = newTestAdapter(config)
          val frameworkAdapters = adapter.loadFrameworks(frameworkNames)

          frameworks
            .zip(frameworkAdapters)
            .collect {
              case (tf, Some(adapter)) => (tf, adapter)
            }
            .toMap
        },

        // Override default to avoid triggering a Test/nativeLink in a Test/compile
        // without losing autocompletion.
        definedTestNames := {
          definedTests
            .map(_.map(_.name).distinct)
            .storeAs(definedTestNames)
            .triggeredBy(loadedTestFrameworks)
            .value
        }
      ) ++ processTestGroupsSettings ++
      PluginCompat.incrementalTestSettings

  /* Set in the scope of each test task, a config-level setting would be
   * replaced by the user's own `Test / testGrouping`. */
  private lazy val processTestGroupsSettings: Seq[Setting[?]] =
    testTaskKeys.flatMap { key =>
      Project.inTask(key)(
        testGrouping := Def.uncached {
          runSubProcessGroupsNatively(
            (Defaults.TaskZero / testGrouping).value,
            loadedTestFrameworks.value.values.flatMap(TestAdapter.of).toSet,
            configuration.value.id,
            streams.value.log
          )
        }
      )
    }

  /* sbt runs a Tests.SubProcess group in a forked JVM, which cannot load native
   * tests. Instead the group runs in a native process of its own. */
  private def runSubProcessGroupsNatively(
      groups: Seq[Tests.Group],
      adapters: Set[TestAdapter],
      configName: String,
      log: sbt.Logger
  ): Seq[Tests.Group] = {
    val subProcessGroups = groups.map(g => g -> g.runPolicy).collect {
      case (group, Tests.SubProcess(options)) => group -> options
    }
    if (subProcessGroups.isEmpty) groups
    else {
      val testNames = groups.flatMap(_.tests.map(_.name).distinct)
      val duplicates = testNames.diff(testNames.distinct).toSet
      for {
        (group, _) <- subProcessGroups
        test <- group.tests.find(test => duplicates(test.name))
      } throw new MessageOnlyException(
        s"Test ${test.name} is in more than one group of `$configName / testGrouping`, " +
          s"including group '${group.name}' using Tests.SubProcess."
      )
      for {
        (group, options) <- subProcessGroups
        dir <- options.workingDirectory if !dir.isDirectory
      } throw new MessageOnlyException(
        s"Working directory $dir of test group '${group.name}' in `$configName / testGrouping` does not exist."
      )

      val jvmOptionGroups = subProcessGroups.collect {
        case (group, options)
            if options.runJVMOptions.nonEmpty || options.bootJars.nonEmpty ||
              options.javaHome.nonEmpty =>
          group.name
      }
      if (jvmOptionGroups.nonEmpty)
        log.warn(
          s"JVM fork options of test groups ${jvmOptionGroups.mkString(", ")} in " +
            s"`$configName / testGrouping` are ignored in Scala Native projects."
        )

      val processGroups = subProcessGroups.map {
        case (group, options) =>
          TestAdapter
            .ProcessGroup(group.tests.map(_.name).toSet)
            .withEnvVars(options.envVars)
            .withWorkingDirectory(options.workingDirectory)
      }
      adapters.foreach(_.setProcessGroups(processGroups))

      // Limit concurrent groups like sbt limits forked JVMs.
      groups.map { group =>
        if (group.runPolicy.isInstanceOf[Tests.SubProcess])
          group
            .withRunPolicy(Tests.InProcess)
            .withTags((Tags.ForkedTestGroup, 1) +: group.tags)
        else group
      }
    }
  }

  /** Called by overridden method in plugin
   *
   *  @see
   *    [[ScalaNativePlugin#projectSettings]]
   */
  lazy val scalaNativeProjectSettings: Seq[Setting[?]] =
    scalaNativeDependencySettings ++
      scalaNativeBaseSettings ++
      inConfig(Compile)(scalaNativeCompileSettings) ++
      inConfig(Test)(scalaNativeTestSettings)

  /* Provider of Scope that can be shared between different threads.
   * Closed automatically when all concurrent users release their access  */
  object SharedScope {
    private val modificationLock = new ReentrantLock()
    private var scope = Scope.unsafe()
    private var counter = 0

    def apply[T](use: Scope => T): T = {
      try use(acquire())
      finally release()
    }

    private def acquire(): Scope = {
      modificationLock.lock()
      try {
        counter += 1
        scope
      } finally modificationLock.unlock()
    }
    private def release() = {
      modificationLock.lock()
      try {
        counter -= 1
        if (counter == 0) {
          scope.close()
          scope = Scope.unsafe()
        }
      } finally modificationLock.unlock()
    }
  }
  private val testAdapters = new AtomicReference[List[TestAdapter]](Nil)

  private def newTestAdapter(config: TestAdapter.Config): TestAdapter = {
    registerResource(testAdapters, new TestAdapter(config))
  }

  /** Run `op`, rethrows `BuildException`s as `MessageOnlyException`s. */
  private def interceptBuildException[T](op: => T): T = {
    try op
    catch {
      case ex: BuildException   => throw new MessageOnlyException(ex.getMessage)
      case ex: LinkingException => throw new MessageOnlyException(ex.getMessage)
    }
  }

  @tailrec
  private final def registerResource[T <: AnyRef](
      l: AtomicReference[List[T]],
      r: T
  ): r.type = {
    val prev = l.get()
    if (l.compareAndSet(prev, r :: prev)) r
    else registerResource(l, r)
  }

  private def resolveSourcesClassPath(
      userConfig: NativeConfig,
      dependencyResolution: DependencyResolution,
      externalClassPath: Classpath,
      log: util.Logger
  )(implicit conv: FileConverter): Seq[Path] = {
    if (!userConfig.sourceLevelDebuggingConfig.enabled) Nil
    else {
      import scala.concurrent.ExecutionContext.Implicits.global
      val tasks = Future.traverse(externalClassPath)(classpath =>
        Future {
          try {
            PluginCompat
              .classpathEntryToModuleID(classpath)
              .toSeq
              // The binary classpath already contains the dependency closure.
              // Resolve only each module's sources, without revisiting its POM's
              // transitive dependencies (including unpublished build snapshots).
              .map(
                _.classifier("sources").withConfigurations(None).intransitive()
              )
              .map(dependencyResolution.wrapDependencyInModule)
              .map(
                dependencyResolution.update(
                  _,
                  UpdateConfiguration(),
                  UnresolvedWarningConfiguration(),
                  util.Logger.Null
                )
              )
              .flatMap(_.right.toOption: @nowarn)
              .flatMap(_.allFiles)
              .filter(_.name.endsWith("-sources.jar"))
              .map(_.toPath())
          } catch {
            case ex: Throwable =>
              log.warn(
                s"Failed to resolved sources of classpath entry '$classpath', source level debuging might work incorrectly"
              )
              log.trace(ex)
              Nil
          }
        }
      )
      Await.result(tasks, Duration.Inf).flatten.sorted
    }
  }

  private def hostJavaSpecificationVersion(): Int = {
    val fullVersion = sys.props
      .get("java.specification.version")
      .orElse(sys.props.get("java.version"))
      .getOrElse("")

    fullVersion.stripPrefix("1.").takeWhile(_.isDigit) match {
      case ""     => 0
      case digits => digits.toInt
    }
  }

  private def checkJVMVersion(logger: util.Logger): Unit = {
    val currentVersion = hostJavaSpecificationVersion()
    if (currentVersion < MinimumSupportedJDK) {
      throw new MessageOnlyException(
        s"Scala Native requires JDK $MinimumSupportedJDK or newer."
      )
    }
    if (currentVersion < WarnOnJDKOlderThan) {
      logger.warn(
        s"Using JDK $currentVersion with Scala Native. " +
          s"Support for running Scala Native on JDK < $WarnOnJDKOlderThan is deprecated - it would be removed in the future; " +
          s"please upgrade to JDK $WarnOnJDKOlderThan or newer."
      )
    }
  }
}
