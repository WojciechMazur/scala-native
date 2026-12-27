package scala.scalanative
package build
package units

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.collection.mutable
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future, Promise}

import scala.scalanative.build.store.{ActionKey, BuildCache, Digest}
import scala.scalanative.codegen.ExcludedMethods
import scala.scalanative.codegen.ExcludedMethods.{
  isMethod, referencesOf, withTraps
}
import scala.scalanative.codegen.llvm.CodeGen
import scala.scalanative.interflow.Interflow
import scala.scalanative.linker.{
  ClassLoader, LinkedEnums, LinktimeIntrinsicCallsResolver, Reach,
  ReachabilityAnalysis
}

/** What a compiled library unit provides to programs and dependent units.
 *
 *  @param exports
 *    symbols other units and programs may refer to: public members, the
 *    metadata of classes, and private members used by inlined bodies
 *  @param hidden
 *    the other symbols defined by the archive
 *  @param excluded
 *    definitions left out of the unit, with the reason
 *  @param externs
 *    C symbols the archive refers to weakly
 *  @param links
 *    libraries of every `@link` of the unit
 *  @param linkCppRuntime
 *    whether the unit needs the C++ runtime
 *  @param defines
 *    names of every `@define` of the unit
 *  @param dynsigs
 *    signatures of the structural calls of the unit
 *  @param enums
 *    enum classes of the unit, see `linker.LinkedEnums`
 */
private[scalanative] final case class UnitManifest(
    exports: Set[nir.Global],
    hidden: Set[nir.Global],
    excluded: Map[nir.Global, String],
    externs: Set[String],
    links: Set[String] = Set.empty,
    linkCppRuntime: Boolean = false,
    defines: Set[String] = Set.empty,
    dynsigs: Set[nir.Sig] = Set.empty,
    enums: Set[nir.Global.Top] = Set.empty
) {
  def defined: Set[nir.Global] = exports ++ hidden

  /** Classes compiled in the unit, or left out of it. Not the array classes, no
   *  unit owns them.
   */
  lazy val classes: Set[nir.Global.Top] =
    (defined.iterator ++ excluded.keysIterator)
      .filterNot(UnitCompile.isArrayClass)
      .map(_.top)
      .toSet

  /** Public methods by the signature structural calls find them with. */
  lazy val methodsByDynsig: Map[nir.Sig, Seq[nir.Global.Member]] =
    exports.toSeq
      .collect {
        case name @ nir.Global.Member(_, sig)
            if sig.isMethod && !sig.isStatic =>
          name
      }
      .groupBy(_.sig.toProxy)

  /** Changes only when what dependants may refer to changes. Not with the array
   *  classes: dependants define the ones they use themselves.
   */
  lazy val exportsDigest: Digest = Digest.of(
    exports.toSeq
      .filterNot(UnitCompile.isArrayClass)
      .map(_.mangle)
      .sorted
      .mkString("\n")
  )

  def serialize: String = {
    def lines(kind: String, names: Set[nir.Global]) =
      names.toSeq.map(name => s"$kind\t${name.mangle}").sorted
    val excludedLines = excluded.toSeq.map {
      case (name, reason) =>
        s"exclude\t${name.mangle}\t${reason.replaceAll("[\t\n]", " ")}"
    }.sorted
    val externLines = externs.toSeq.sorted.map(symbol => s"extern\t$symbol")
    val linkLines = links.toSeq.sorted.map(name => s"link\t$name") ++
      (if (linkCppRuntime) Seq("cpp") else Nil)
    val defineLines = defines.toSeq.sorted.map(name => s"define\t$name")
    val dynsigLines = dynsigs.toSeq.map(sig => s"dynsig\t${sig.mangle}").sorted
    (lines("export", exports) ++ lines("hidden", hidden) ++ excludedLines ++
      externLines ++ linkLines ++ defineLines ++ dynsigLines ++
      lines("enum", enums.toSet[nir.Global])).mkString("", "\n", "\n")
  }
}

private[scalanative] object UnitManifest {
  def parse(text: String): UnitManifest = {
    val exports = Set.newBuilder[nir.Global]
    val hidden = Set.newBuilder[nir.Global]
    val excluded = Map.newBuilder[nir.Global, String]
    val externs = Set.newBuilder[String]
    val links = Set.newBuilder[String]
    val defines = Set.newBuilder[String]
    val dynsigs = Set.newBuilder[nir.Sig]
    val enums = Set.newBuilder[nir.Global.Top]
    var linkCppRuntime = false
    text.split('\n').foreach { line =>
      line.split('\t') match {
        case Array("export", name) =>
          exports += nir.Unmangle.unmangleGlobal(name)
        case Array("hidden", name) =>
          hidden += nir.Unmangle.unmangleGlobal(name)
        case Array("exclude", name, reason) =>
          excluded += nir.Unmangle.unmangleGlobal(name) -> reason
        case Array("extern", symbol) => externs += symbol
        case Array("link", name)     => links += name
        case Array("cpp")            => linkCppRuntime = true
        case Array("define", name)   => defines += name
        case Array("dynsig", sig)    => dynsigs += new nir.Sig(sig)
        case Array("enum", name)     =>
          enums += nir.Unmangle.unmangleGlobal(name).top
        case _ => ()
      }
    }
    UnitManifest(
      exports.result(),
      hidden.result(),
      excluded.result(),
      externs.result(),
      links.result(),
      linkCppRuntime,
      defines.result(),
      dynsigs.result(),
      enums.result()
    )
  }
}

/** A compiled library unit: an archive with one object per source file.
 *
 *  @param library
 *    the shared library of the unit, with its native code, when units are
 *    linked dynamically
 *  @param sections
 *    the object registering the static sections of an image with the runtime,
 *    linked into every image when units are linked dynamically
 */
private[scalanative] final case class CompiledUnit(
    unit: BuildUnit,
    archive: Path,
    manifest: UnitManifest,
    library: Option[Path] = None,
    sections: Option[Path] = None
) {

  /** Whether the shared library holds the native code of `entry`. */
  def holdsNativeCode(entry: Path): Boolean =
    library.isDefined && unit.entries.exists {
      case (e, _) => e.toAbsolutePath() == entry.toAbsolutePath()
    }
}

/** What other units and programs are compiled against, known before the code of
 *  the unit is compiled.
 *
 *  @param sections
 *    see `CompiledUnit`
 */
private[scalanative] final case class DescribedUnit(
    unit: BuildUnit,
    manifest: UnitManifest,
    sections: Option[Path]
)

/** Compiles every definition of a library unit, independently of the programs
 *  that will link it.
 *
 *  A unit is a function of its classpath entries, the signatures of its
 *  dependencies and the settings reaching its code, see `settingsOf`. Nothing
 *  else of a program may enter it: its key would not tell.
 *
 *  All definitions of the unit are reached, with whatever they need from its
 *  dependencies. A definition referring to a symbol missing from the classpath,
 *  unsupported in the configuration, listed in
 *  `NativeConfig.libraryExclusions`, or itself excluded, is left out: as when
 *  linking a whole program, reaching it is an error, so libraries never depend
 *  on the programs using them. Class metadata is kept: virtual table slots of
 *  excluded methods call a trap instead. Programs link the archive and pull
 *  only the objects they refer to.
 */
private[scalanative] object UnitCompile {

  /** Manifests parsed by this JVM, by digest: the manifest of the runtime unit
   *  lists thousands of symbols, read by every build using it.
   */
  private val manifests =
    new java.util.concurrent.ConcurrentHashMap[Digest, UnitManifest]
  private final val MaxManifests = 256

  private def parsedManifest(path: Path, cache: BuildCache): UnitManifest = {
    val digest = cache.digest(path)
    Option(manifests.get(digest)).getOrElse {
      val manifest = UnitManifest.parse(
        new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
      )
      if (manifests.size() >= MaxManifests) manifests.clear()
      manifests.put(digest, manifest)
      manifest
    }
  }
  final val FormatVersion = 21

  /** Units lowered at once, for all builds in this JVM: up to 4, as their
   *  definitions have to fit in the heap.
   */
  private val lowering = {
    val fitting = Runtime.getRuntime().maxMemory() / (768L * 1024 * 1024)
    new java.util.concurrent.Semaphore(fitting.max(1L).min(4L).toInt)
  }

  /** Compiles the library units of `partition` as stored actions, each once its
   *  dependencies are described: their code may still be compiling. Returns
   *  them by index in the partition, library units only.
   */
  def all(
      config: Config,
      partition: Seq[BuildUnit],
      loader: ClassLoader,
      cache: BuildCache
  )(implicit ec: ExecutionContext): Map[Int, CompiledUnit] = {
    val owners = ownersOf(partition, config.classPath)
    val described = mutable.HashMap.empty[Int, Future[DescribedUnit]]
    val compiled = mutable.LinkedHashMap.empty[Int, Future[CompiledUnit]]
    // Found once: cleans up the directory all units unpack their C sources to.
    // The directories follow from the config of the program
    lazy val nativeLibs = NativeLib.findNativeLibs(config)
    BuildThreads.withWaitingThreads { unitThreads =>
      partition.zipWithIndex.foreach {
        // Entries without Scala Native classes of their own need no library
        case (unit, index)
            if isLibrary(config, unit) && owned(unit, index, owners).nonEmpty =>
          val dependencies = transitiveDependencies(partition, index)
          // Dependencies outside libraries are never compiled apart
          if (dependencies.forall(compiled.contains)) {
            val description = Promise[DescribedUnit]()
            val linking = Future
              .sequence(dependencies.map(i => described(i).map(i -> _)))
              .map { dependencies =>
                compileUnit(
                  config,
                  partition,
                  index,
                  dependencies.toMap,
                  owners,
                  loader,
                  cache,
                  () => nativeLibs,
                  description.trySuccess(_)
                )
              }(unitThreads)
            linking.failed.foreach(description.tryFailure(_))
            described(index) = description.future
            compiled(index) = Future
              .sequence(dependencies.map(compiled))
              .zip(linking)
              .map { case (dependencies, link) => link(dependencies) }(
                unitThreads
              )
          }
        case _ => ()
      }
      // Reports the first failure once no unit is being compiled
      compiled.values.foreach(Await.ready(_, Duration.Inf))
      compiled.map {
        case (index, unit) => index -> Await.result(unit, Duration.Inf)
      }.toMap
    }
  }

  /** Units without code of the linked module, the one being edited. When it is
   *  not known, units made only of jars.
   */
  def isLibrary(config: Config, unit: BuildUnit): Boolean = {
    val module = config.moduleClassPath
    unit.entries.forall {
      case (entry, _) =>
        if (module.isEmpty) Files.isRegularFile(entry)
        else !module.contains(entry)
    }
  }

  /** The unit of each class: the first entry of `classpath` defining a class
   *  owns it, as when linking.
   */
  def ownersOf(
      partition: Seq[BuildUnit],
      classpath: Seq[Path]
  ): Map[nir.Global.Top, Int] = {
    val owners = mutable.HashMap.empty[nir.Global.Top, Int]
    val rank = classpath.zipWithIndex.reverse.toMap
    partition.zipWithIndex
      .flatMap {
        case (unit, index) => unit.entries.map { case (e, l) => (e, l, index) }
      }
      .sortBy { case (entry, _, _) => rank.getOrElse(entry, Int.MaxValue) }
      .foreach {
        case (_, library, index) =>
          library.classes.foreach { cls =>
            if (!owners.contains(cls.name)) owners(cls.name) = index
          }
      }
    // Stubs added when `checkFeatures` is off are compiled with the runtime
    owners
      .get(nir.Rt.Object.name)
      .foreach(owners(Reach.UnsupportedFeature.Class) = _)
    owners.toMap
  }

  /** The classes compiled in `unit`: not the ones another entry shadows. */
  private def owned(
      unit: BuildUnit,
      index: Int,
      owners: Map[nir.Global.Top, Int]
  ): Seq[ClassIndex] =
    unit.entries
      .flatMap(_._2.classes)
      .filter(cls => owners.get(cls.name).contains(index))

  /** The unit `name` belongs to. Classes synthesized for lambdas belong to the
   *  class declaring the implementation, see `LambdaClasses.withOwners`.
   */
  private def ownerOf(
      owners: Map[nir.Global.Top, Int],
      name: nir.Global.Top
  ): Option[Int] =
    owners.get(name).orElse {
      name.id.lastIndexOf(nir.LambdaDescriptor.ClassNameInfix) match {
        case -1  => None
        case end => owners.get(nir.Global.Top(name.id.substring(0, end)))
      }
    }

  /** Classes of arrays of references and their markers belong to no library:
   *  every unit using one defines it, the linker keeps one of the equal copies.
   */
  private[units] def isArrayClass(name: nir.Global): Boolean =
    nir.Type.isSyntheticArrayClass(name.top) || nir.Type.isArrayMarker(name.top)

  def transitiveDependencies(
      partition: Seq[BuildUnit],
      index: Int
  ): Seq[Int] = {
    val seen = mutable.LinkedHashSet.empty[Int]
    def visit(i: Int): Unit = partition(i).dependencies.foreach { dep =>
      if (seen.add(dep)) visit(dep)
    }
    visit(index)
    seen.toSeq.sorted
  }

  /** The part of the config of a program that the code of a unit depends on, so
   *  that programs differing in the rest share the unit. Settings are dropped
   *  one by one: a new one applies to units until listed here.
   *
   *  @param services
   *    the enabled providers of the services the unit may load
   */
  private def settingsOf(
      config: Config,
      unit: BuildUnit,
      services: Map[nir.Global.Top, Seq[nir.Global.Top]]
  ): Config = {
    val entries = unit.entries.map(_._1)
    // Jars of sources are known to the build tool or next to the library
    val sources = entries.flatMap { entry =>
      val name = entry.getFileName.toString.stripSuffix(".jar") + "-sources.jar"
      config.sourcesClassPath
        .find(_.getFileName.toString == name)
        .orElse(Some(entry.resolveSibling(name)).filter(Files.exists(_)))
    }
    optimized(config, entries)
      .withClassPath(entries)
      .withModuleClassPath(Nil)
      .withSourcesClassPath(sources)
      .withCompilerConfig { c =>
        c.withServiceProviders(services.map {
          case (service, providers) => service.id -> providers.map(_.id)
        }).withBaseName("")
          .withEmbedResources(false)
          .withResourceIncludePatterns(Nil)
          .withResourceExcludePatterns(Nil)
          .withCheck(false)
          .withCheckFatalWarnings(false)
          .withDump(false)
          .withOptimizerConfig(OptimizerConfig.empty)
          .withIncrementalCompilation(true)
      }
  }

  /** The enabled providers of the services `classes` refer to. Providers may be
   *  in any library or in the program: calls loading one the unit does not
   *  depend on are left out of the unit.
   */
  private def servicesOf(
      config: Config,
      classes: Seq[ClassIndex],
      owners: Map[nir.Global.Top, Int],
      loader: ClassLoader
  ): Map[nir.Global.Top, Seq[nir.Global.Top]] = {
    val enabled = config.compilerConfig.serviceProviders
    val referred =
      if (enabled.isEmpty) Set.empty[nir.Global.Top]
      else
        classes
          .filter(cls => (cls.name +: cls.references).exists(isServiceLoader))
          .flatMap(cls => cls.name +: cls.references)
          .toSet
    loader.definedServicesProviders.flatMap {
      case (service, providers) if referred.contains(service) =>
        val names = enabled.getOrElse(service.id, Nil).toSet
        val found =
          providers.filter(p => names.contains(p.id) && owners.contains(p))
        if (found.isEmpty) None else Some(service -> found.toSeq)
      case _ => None
    }
  }

  private def isServiceLoader(name: nir.Global.Top): Boolean =
    name == LinktimeIntrinsicCallsResolver.ServiceLoader ||
      name == LinktimeIntrinsicCallsResolver.ServiceLoaderModule

  /** Sources of a module of the project being built are found in the working
   *  directory, other libraries never take theirs from it.
   */
  private def isLocal(unit: BuildUnit): Boolean =
    isLocal(unit.entries.map(_._1))
  private def isLocal(entries: Seq[Path]): Boolean = {
    val cwd = Paths.get("").toAbsolutePath()
    entries.exists(_.toAbsolutePath().normalize().startsWith(cwd))
  }

  /** Clang optimizes the code of libraries in debug builds: they are compiled
   *  once, modules of the project after each change.
   */
  private[build] def optimized(config: Config, entries: Seq[Path]): Config =
    if (config.compilerConfig.optimize && config.mode == Mode.debug &&
        (!isLocal(entries) || Discover.granularOptimizesModules()))
      // Options of the user come later and win
      config.withCompilerConfig(_.withCompileOptions("-O1" +: _))
    else config

  /** Compiles the unit, and passes on its description as soon as it is known.
   *  Returns how to link it with its compiled dependencies.
   */
  private def compileUnit(
      programConfig: Config,
      partition: Seq[BuildUnit],
      index: Int,
      dependencies: Map[Int, DescribedUnit],
      owners: Map[nir.Global.Top, Int],
      loader: ClassLoader,
      cache: BuildCache,
      nativeLibs: () => Seq[NativeLib],
      onDescribed: DescribedUnit => Unit
  )(implicit ec: ExecutionContext): Seq[CompiledUnit] => CompiledUnit = {
    val unit = partition(index)
    val classes = owned(unit, index, owners)
    val services = servicesOf(programConfig, classes, owners, loader)
    val config = settingsOf(programConfig, unit, services)
    // By what enters the key only: the order of the partition depends on the
    // rest of the classpath, the digest of a dependency on its method bodies
    val orderedDependencies = dependencies.values.toSeq.sortBy { dep =>
      (dep.unit.abiDigest.hash, dep.manifest.exportsDigest.hash)
    }
    val id = unit.digest.hash.take(16)
    val dir = config.workDir.resolve("units").resolve(id)
    val archive = dir.resolve("unit.a")
    val manifestPath = dir.resolve("unit.exports")
    val native =
      if (!config.compilerConfig.useDynamicLibraries) None
      else {
        // Units without the runtime native code reuse the object of a
        // dependency
        val dependencySections =
          orderedDependencies.flatMap(_.sections).headOption
        Some(
          Native(
            dir.resolve("natives.a"),
            dir.resolve("sections.o"),
            dependencySections
          )
        )
      }
    val key = ActionKey
      .builder("compile-unit", FormatVersion)
      .add("unit", unit.digest)
      .addAll("classes", classes.map(_.name.id).sorted)
      // Linking options only reach the shared library
      .add(
        "plan",
        Digest.of(
          unitPlan(config.withCompilerConfig(_.withLinkingOptions(Nil)))
        )
      )
    orderedDependencies.foreach { dep =>
      key
        .add("dependency-abi", dep.unit.abiDigest)
        .add("dependency-exports", dep.manifest.exportsDigest)
    }
    if (config.compilerConfig.sourceLevelDebuggingConfig.enabled &&
        isLocal(unit))
      key.add("sources-in", Paths.get("").toAbsolutePath().toString)
    native.flatMap(_.dependencySections).foreach { sections =>
      key.add("dependency-sections", cache.digest(sections))
    }
    val outputs = Seq("archive" -> archive, "manifest" -> manifestPath) ++
      native.toSeq.flatMap { native =>
        Seq("natives" -> native.archive, "sections" -> native.sections)
      }
    def describedBy(manifest: UnitManifest) =
      DescribedUnit(unit, manifest, native.map(_.sections))
    // Programs built at once compile each unit once
    cache.run(key.result(), outputs, exclusive = true) {
      val visible = dependencies.keySet
      compileSources(
        config,
        programConfig,
        unit,
        index,
        dependencies,
        owners,
        new ClassLoader.OfUnit(
          loader,
          owned = owners.get(_).contains(index),
          dependencies = owners.get(_).exists(visible),
          services
        ).remembering,
        cache,
        dir,
        archive,
        native,
        nativeLibs,
        onManifest = { manifest =>
          IO.write(manifestPath, manifest.serialize)
          onDescribed(describedBy(manifest))
        }
      )
    }
    val manifest = parsedManifest(manifestPath, cache)
    onDescribed(describedBy(manifest))
    (dependencies: Seq[CompiledUnit]) =>
      CompiledUnit(
        unit,
        archive,
        manifest,
        native.map(n =>
          link(
            config,
            manifest,
            archive,
            n,
            dependencies.flatMap(_.library),
            cache
          )
        ),
        native.map(_.sections)
      )
  }

  /** The native code of a unit linked dynamically: an archive of its objects,
   *  and the object registering the static sections of an image.
   */
  private case class Native(
      archive: Path,
      sections: Path,
      dependencySections: Option[Path]
  )

  /** Links the shared library of a unit into the library directory of the build
   *  cache, see `BuildCache.libraryDir`. Libraries are named after their
   *  inputs, dependencies included: they never change once linked, so builds
   *  and machines can share them, and they find each other in the same
   *  directory wherever it is.
   */
  private def link(
      config: Config,
      manifest: UnitManifest,
      archive: Path,
      native: Native,
      dependencies: Seq[Path],
      cache: BuildCache
  ): Path = {
    val dependencyLibraries = dependencies.sortBy(_.getFileName.toString)
    // Libraries of other platforms are left out, Scala externs being weak
    val links =
      manifest.links.toSeq.sorted.filter(LLVM.isLinkable(config, _))
    // On macOS the debug information stays in the objects of the unit: it is
    // linked into a dSYM next to the library, stored with it
    val positions =
      config.compilerConfig.sourceLevelDebuggingConfig.generateFunctionSourcePositions
    val dsymutil =
      if (config.targetsMac && positions)
        Discover.tryDiscover("dsymutil", "LLVM_BIN").toOption
      else None
    val keyBuilder = ActionKey
      .builder("link-unit", FormatVersion)
      .add("plan", Digest.of(unitPlan(config)))
      .add("archive", cache.digest(archive))
      .add("natives", cache.digest(native.archive))
      .add("sections", cache.digest(native.sections))
      .addAll("dependencies", dependencyLibraries.map(_.getFileName.toString))
      .addAll("links", links)
      .add("cpp", manifest.linkCppRuntime.toString)
    val key = dsymutil
      .fold(keyBuilder)(path =>
        keyBuilder.add("dsymutil", BuildCache.toolchain(path))
      )
      .result()
    val extension = if (config.targetsMac) "dylib" else "so"
    val library =
      cache.libraryDir.resolve(s"libsn-${key.hash.take(16)}.$extension")
    val debugInfo = dsymutil.toSeq.flatMap { _ =>
      Seq("dsym", "dsym-info").zip(LLVM.dsymFiles(library))
    }
    cache.run(key, ("library" -> library) +: debugInfo, exclusive = true) {
      LLVM.linkSharedLibrary(
        config,
        manifest.linkCppRuntime,
        links,
        Seq(archive, native.archive),
        Seq(native.sections),
        dependencyLibraries,
        manifest.externs.toSeq,
        library
      )
      dsymutil.foreach(LLVM.linkDebugInfo(config, _, library))
    }
    if (dsymutil.nonEmpty)
      cache.sourcesRoot.foreach(LLVM.writeSourceRemapping(library, _))
    library
  }

  // What unit code depends on besides its definitions: the build plan without
  // the classpath, the artifact and the location of libraries
  private def unitPlan(config: Config): String = {
    val plan = Build.plan(config.withClassPath(Nil).withMainClass(None))
    plan.inputs
      .filterNot {
        case (name, _) => Set("classpath", "artifact", "libraries")(name)
      }
      .mkString("\n")
  }

  /** The IR of the definitions of `unit`, being written, and what its manifest
   *  needs.
   */
  private case class Generated(
      irFiles: Seq[Future[(Path, Set[String])]],
      kept: Set[nir.Global],
      excluded: Map[nir.Global, String],
      exports: Set[nir.Global]
  )

  /* Lowers the definitions of `unit` and writes their IR. A method of its own,
   * so that the lowered definitions and the metadata, the largest part of the
   * memory a unit takes, are garbage once the IR is written, before it is
   * compiled.
   */
  private def generate(
      config: Config,
      unit: BuildUnit,
      index: Int,
      dependencies: Map[Int, DescribedUnit],
      owners: Map[nir.Global.Top, Int],
      analysis: ReachabilityAnalysis.Result,
      cache: BuildCache,
      dir: Path
  )(implicit ec: ExecutionContext): Generated = {
    // Which arrays a dependency uses is no part of its interface
    val provided = dependencies.values
      .flatMap(_.manifest.exports)
      .filterNot(isArrayClass)
      .toSet
    val (loaded, unanalyzed) = withoutUnanalyzed(analysis)
    val analyzed =
      if (!config.compilerConfig.optimize) loaded
      else
        config.logger.time(s"Optimizing ${describe(unit)}")(
          loaded.withDefns(
            Await.result(
              // Other modes inline small methods, also those excluded below:
              // their callers would be excluded as well
              Interflow.optimize(
                config.withCompilerConfig(_.withMode(Mode.debug)),
                loaded
              ),
              Duration.Inf
            )
          )
        )
    val (meta, lowered, unlowered) = Await.result(
      CodeGen.lowerUnit(config, analyzed, provided),
      Duration.Inf
    )
    def isOwned(defn: nir.Defn) =
      isArrayClass(defn.name) ||
        ownerOf(owners, defn.name.top).contains(index)
    val candidates = lowered.filter {
      case _: nir.Defn.Declare => false
      case defn                => isOwned(defn)
    }
    val references =
      inParallel(candidates)(defn => defn.name -> referencesOf(defn)).toMap
    val (declarations, undeclared) =
      CodeGen.declareMissing(
        analysis,
        references.valuesIterator.flatten,
        lowered
      )(
        meta,
        config.logger
      )
    val env = lowered ++ declarations :+ ExcludedMethods.Trap
    val ignored = exclusionsOf(config, lowered.filter(isOwned))
    val failed = unanalyzed.map { case (n, r) => n -> s"unanalyzed, $r" } ++
      unlowered.map { case (n, r) => n -> s"cannot be lowered: $r" } ++
      uncallable(lowered.filter(isOwned)) ++ ignored
    val Partition(kept, excluded, trapped) = partition(
      env,
      failed,
      analysis.unavailable ++ undeclared,
      provided,
      references,
      isOwned,
      owners
    )
    val selected = lowered.collect {
      case defn if kept.contains(defn.name) =>
        trapped.get(defn.name).fold(defn)(withTraps(defn, _))
    }

    // Sources of jars are referred to through the store, so that the code of
    // the unit does not depend on the build that generated it
    val irFiles = CodeGen.emitUnit(
      config,
      meta,
      env,
      selected,
      dir.resolve("ir"),
      cache.jarSources,
      localSources = isLocal(unit)
    )
    Generated(
      irFiles,
      kept,
      excluded,
      exported(lowered, kept)
    )
  }

  private def compileSources(
      config: Config,
      programConfig: Config,
      unit: BuildUnit,
      index: Int,
      dependencies: Map[Int, DescribedUnit],
      owners: Map[nir.Global.Top, Int],
      unitLoader: ClassLoader,
      cache: BuildCache,
      dir: Path,
      archive: Path,
      native: Option[Native],
      nativeLibs: () => Seq[NativeLib],
      onManifest: UnitManifest => Unit
  )(implicit ec: ExecutionContext): Unit = {
    // Shared libraries hold position independent code exporting its symbols
    val unitConfig =
      if (native.isEmpty) config
      else
        config.withCompilerConfig(
          _.withCompileOptions(_ ++ Seq("-fPIC", "-fvisibility=default"))
        )
    // Objects of earlier compilations of the unit are reused through the
    // build cache, stale ones must not end up in the archive
    if (Files.isDirectory(dir)) IO.deleteRecursive(dir)
    Files.createDirectories(dir)

    // Compilers write to the directories of the build until they finish
    var started = Seq.empty[Future[Any]]
    try {
      // The definitions are garbage once their IR is written
      lowering.acquire()
      val (manifest, natives, objects) =
        try {
          val analysis = reach(config, unit, index, owners, unitLoader)
          val toolchainAnalysis = analysis.ofNativeCode
          // Compiled while the definitions are lowered. Archives leave it to
          // the program, which finds the objects in the build cache
          val natives = compileNatives(
            if (native.isEmpty) programConfig else unitConfig,
            unit,
            toolchainAnalysis,
            cache,
            nativeLibs(),
            // As programs do, the code of shared libraries already is
            optimize = native.isEmpty
          )
          started :+= natives
          // For the shared library, or the program linked with the archive
          started ++= analysis.links.map { link =>
            Future(LLVM.isLinkable(config, link.name))(BuildThreads.compilers)
          }
          val generated =
            generate(
              config,
              unit,
              index,
              dependencies,
              owners,
              analysis,
              cache,
              dir
            )
          val objects = generated.irFiles.map(_.flatMap {
            case (ir, _) =>
              // Objects compiled from the same IR by an earlier version of the
              // unit are reused
              val stored = LLVM.StoredCompile(
                cache,
                inputs = cache.digest(ir),
                root = config.workDir
              )
              LLVM.compile(
                unitConfig,
                toolchainAnalysis,
                ir,
                configChanged = false,
                Nil,
                Some(stored)
              )(BuildThreads.compilers)
          })
          started ++= objects
          (describe(config, unit, analysis, generated), natives, objects)
        } finally lowering.release()

      val nativeObjects = Await.result(natives, Duration.Inf)
      native.foreach(archiveNatives(config, unit, nativeObjects, _))
      onManifest(manifest)
      LLVM.archive(
        config,
        Await
          .result(Future.sequence(objects), Duration.Inf)
          .sortBy(_.getFileName.toString),
        archive
      )
    } finally started.foreach(Await.ready(_, Duration.Inf))
  }

  /** Every definition of `unit` and what code generation needs. */
  private def reach(
      config: Config,
      unit: BuildUnit,
      index: Int,
      owners: Map[nir.Global.Top, Int],
      unitLoader: ClassLoader
  )(implicit ec: ExecutionContext): ReachabilityAnalysis.Result = {
    val entries = inParallel(owned(unit, index, owners).map(_.name)) { cls =>
      cls +: unitLoader.load(cls).toSeq.flatten.map(_.name)
    }.flatten ++ ScalaNative.entries(config.withMainClass(None))
    config.logger.time(s"Reaching unit ${describe(unit)}") {
      Reach(config, entries, unitLoader, allowUnavailable = true) match {
        case result: ReachabilityAnalysis.Result => result
        case _ => throw new BuildException("Unit analysis failed")
      }
    }
  }

  /** The manifest of the unit, once its IR is written. */
  private def describe(
      config: Config,
      unit: BuildUnit,
      analysis: ReachabilityAnalysis.Result,
      generated: Generated
  )(implicit ec: ExecutionContext): UnitManifest = {
    import generated.{excluded, exports, irFiles, kept}
    val externs = Await
      .result(Future.sequence(irFiles), Duration.Inf)
      .flatMap { case (_, externs) => externs }
      .toSet
    config.logger.debug(
      s"Unit ${describe(unit)}: ${exports.size} exported and " +
        s"${kept.size - exports.size} hidden definitions, " +
        s"${excluded.size} excluded"
    )
    UnitManifest(
      exports,
      kept -- exports,
      excluded,
      externs,
      analysis.links.map(_.name).toSet,
      analysis.linkCppRuntime,
      analysis.preprocessorDefinitions.map(_.name).toSet,
      analysis.dynsigs.toSet,
      LinkedEnums
        .linked(analysis)
        .collect { case (cls, values) if kept.contains(values) => cls }
        .toSet
    )
  }

  /** Compiles the native code of the classpath entries of `unit`, with every
   *  definition of the unit reached.
   */
  private def compileNatives(
      config: Config,
      unit: BuildUnit,
      analysis: ReachabilityAnalysis.Result,
      cache: BuildCache,
      nativeLibs: Seq[NativeLib],
      optimize: Boolean
  ): Future[Seq[Path]] = {
    implicit val ec: ExecutionContext = BuildThreads.compilers
    val entries = unit.entries.map(_._1.toAbsolutePath()).toSet
    val libraries =
      nativeLibs.filter(lib => entries.contains(lib.src.toAbsolutePath()))
    // Does not wait for the compilers of other units
    if (libraries.isEmpty) Future.successful(Nil)
    else
      Future
        .traverse(libraries) { lib =>
          NativeLib.compileNativeLibrary(
            if (optimize) optimized(config, Seq(lib.src)) else config,
            analysis,
            lib,
            Some(cache)
          )
        }
        .map(_.flatten)
  }

  /** Archives the objects `natives` of the native code of `unit`. The object
   *  registering the static sections of the library comes from that native code
   *  or from a dependency.
   */
  private def archiveNatives(
      config: Config,
      unit: BuildUnit,
      natives: Seq[Path],
      native: Native
  ): Unit = {
    val (own, others) =
      natives.partition(_.getFileName.toString.startsWith(SectionsSource))
    own.headOption.orElse(native.dependencySections) match {
      case Some(sections) => Files.copy(sections, native.sections)
      case None           =>
        throw new BuildException(
          s"No $SectionsSource for the library of ${describe(unit)}"
        )
    }
    LLVM.archive(config, others.sortBy(_.toString), native.archive)
  }

  private final val SectionsSource = "staticSections.c"

  /** Methods referring to symbols the analysis has no information about, such
   *  as members of missing classes, cannot be lowered. They are only declared,
   *  and so are methods calling them, and reported as unavailable.
   */
  private def withoutUnanalyzed(
      analysis: ReachabilityAnalysis.Result
  )(implicit
      ec: ExecutionContext
  ): (ReachabilityAnalysis.Result, Map[nir.Global, String]) = {
    def isAnalyzed(name: nir.Global) = analysis.infos.get(name).exists {
      case _: linker.Unavailable => false
      case _                     => true
    }
    val references = inParallel(analysis.defns) {
      case defn: nir.Defn.Define => Some(defn.name -> nirReferences(defn))
      case _                     => None
    }.flatten.toMap[nir.Global, Set[nir.Global]]
    val declared =
      spread(references, Map.empty, isUsed = (_, _) => true, isAnalyzed)
    val defns = analysis.defns.map {
      case defn: nir.Defn.Define if declared.contains(defn.name) =>
        nir.Defn.Declare(defn.attrs, defn.name, defn.ty)(defn.pos)
      case defn => defn
    }
    (analysis.withDefns(defns), declared)
  }

  // Symbols that lowering looks up in the analysis
  private def nirReferences(defn: nir.Defn.Define): Set[nir.Global] = {
    val found = mutable.HashSet.empty[nir.Global]
    def refType(ty: nir.Type): Unit = ty match {
      case nir.Type.Ref(name, _, _) => found += name
      case _                        => ()
    }
    val traverse = new nir.Traverse {
      override def onOp(op: nir.Op): Unit = {
        op match {
          case nir.Op.Classalloc(name, _)       => found += name
          case nir.Op.Fieldload(_, _, name)     => found += name
          case nir.Op.Fieldstore(_, _, name, _) => found += name
          case nir.Op.Field(_, name)            => found += name
          case nir.Op.Module(name)              => found += name
          case nir.Op.Lambda(desc, _, _)        => found ++= desc.traits
          // Dispatch and type tests use the class of the receiver
          case nir.Op.Method(obj, _)    => refType(obj.ty)
          case nir.Op.Dynmethod(obj, _) => refType(obj.ty)
          case nir.Op.Is(ty, _)         => refType(ty)
          case nir.Op.As(ty, _)         => refType(ty)
          case _                        => ()
        }
        super.onOp(op)
      }
      override def onVal(value: nir.Val): Unit = {
        value match {
          case nir.Val.Global(name, _) if name != defn.name => found += name
          case nir.Val.ClassOf(name)                        => found += name
          case _                                            => ()
        }
        super.onVal(value)
      }
    }
    traverse.onDefn(defn)
    found.toSet
  }

  private final case class Partition(
      kept: Set[nir.Global],
      excluded: Map[nir.Global, String],
      // Methods replaced by the trap in the metadata of a class, by metadata
      trapped: Map[nir.Global, Set[nir.Global]]
  )

  /** Which definitions of the unit are compiled into it, and which are left
   *  out. `failed` definitions cannot be compiled, `unknown` symbols are
   *  missing or unsupported. A definition referring to an excluded or missing
   *  symbol, or to a dependency symbol that is not exported, is excluded too,
   *  except references of class metadata to methods: those call the trap.
   */
  private def partition(
      env: Seq[nir.Defn],
      failed: Map[nir.Global, String],
      unknown: Set[nir.Global],
      provided: Set[nir.Global],
      references: Map[nir.Global, Set[nir.Global]],
      isOwned: nir.Defn => Boolean,
      owners: Map[nir.Global.Top, Int]
  )(implicit ec: ExecutionContext): Partition = {
    val byName = env.map(defn => defn.name -> defn).toMap
    def isMetadata(name: nir.Global) =
      byName.get(name).exists(ExcludedMethods.isMetadata)
    // Declared C functions are provided by native code
    def isExtern(name: nir.Global) = byName.get(name).exists {
      case defn: nir.Defn.Declare =>
        defn.attrs.isExtern || defn.name.sig.isExtern
      case _ => false
    }
    // Whether something defines it, unless the unit excludes it
    def isKnown(ref: nir.Global): Boolean =
      !unknown.contains(ref) && !unknown.contains(ref.top) && {
        references.contains(ref) || provided.contains(ref) || isExtern(ref) ||
        // Symbols of no class are generated once per program
        ownerOf(owners, ref.top).isEmpty
      }
    val excluded = spread(
      references,
      failed.filter { case (name, _) => byName.get(name).exists(isOwned) },
      // Slots of excluded methods call the trap
      isUsed = (name, ref) => !(isMethod(ref) && isMetadata(name)),
      isKnown
    )
    def isAvailable(ref: nir.Global) = !excluded.contains(ref) && isKnown(ref)
    val kept = withoutUnusedArrays(
      references.keySet.toSet[nir.Global] -- excluded.keySet,
      references
    )
    val trapped = kept.iterator
      .filter(isMetadata)
      .map(name => name -> references(name).filter(r => !isAvailable(r)))
      .filter(_._2.nonEmpty)
      .toMap
    Partition(kept, excluded, trapped)
  }

  /** The definitions `failed` with a reason, and the ones referring to a symbol
   *  that is not `isKnown` or to another one of the result, directly or not.
   *  References that are not `isUsed` do not count.
   */
  private def spread(
      references: Map[nir.Global, Set[nir.Global]],
      failed: Map[nir.Global, String],
      isUsed: (nir.Global, nir.Global) => Boolean,
      isKnown: nir.Global => Boolean
  )(implicit ec: ExecutionContext): Map[nir.Global, String] = {
    val all = references.toSeq
    // The first of the references that are the reason, for reproducible units
    def referringTo(reason: String, known: Map[nir.Global, String])(
        isReason: nir.Global => Boolean
    ) = inParallel(all) {
      case (name, refs) =>
        if (known.contains(name)) None
        else
          refs.iterator
            .filter(ref => isReason(ref) && isUsed(name, ref))
            .map(_.mangle)
            .reduceOption((a, b) => if (a < b) a else b)
            .map(ref => name -> s"$reason $ref")
    }.flatten.toMap

    var last = failed ++ referringTo("refers to", failed)(!isKnown(_))
    var result = last
    while (last.nonEmpty) {
      val previous = last
      last = referringTo("refers to excluded", result)(previous.contains)
      result ++= last
    }
    result
  }

  private def inParallel[T, R](elems: Seq[T])(f: T => R)(implicit
      ec: ExecutionContext
  ): Seq[R] = {
    val size = elems.size / (4 * util.procs) + 1
    val parts = elems.grouped(size).toSeq
    Await
      .result(
        Future.sequence(parts.map(part => Future(part.map(f)))),
        Duration.Inf
      )
      .flatten
  }

  // The analysis also reaches the arrays in signatures of dependencies
  private def withoutUnusedArrays(
      kept: Set[nir.Global],
      references: Map[nir.Global, Set[nir.Global]]
  ): Set[nir.Global] = {
    val (arrays, others) = kept.partition(isArrayClass)
    val used = mutable.HashSet.empty[nir.Global.Top]
    var todo = others.toList
    while (todo.nonEmpty) {
      val name = todo.head
      todo = todo.tail
      references(name).foreach { ref =>
        if (arrays.contains(ref) && used.add(ref.top)) todo ::= ref
      }
    }
    others ++ arrays.filter(name => used.contains(name.top))
  }

  /** Constructors of classes standing for primitive or struct types, such as
   *  `scala.Unit` or `RawSize`. Nothing calls them, only compiling whole
   *  libraries reaches them, and such a value is no valid receiver.
   */
  private def uncallable(defns: Seq[nir.Defn]): Map[nir.Global, String] =
    defns.collect {
      case nir.Defn.Define(
            _,
            name @ nir.Global.Member(_, sig),
            nir.Type.Function(receiver +: _, _),
            _,
            _
          ) if sig.isCtor && !isObject(receiver) =>
        name -> "is a constructor of a primitive type"
    }.toMap

  private def isObject(ty: nir.Type): Boolean = ty match {
    case nir.Type.Unit       => false
    case _: nir.Type.RefKind => true
    case _                   => false
  }

  /** Owned definitions matching `NativeConfig.libraryExclusions`. */
  private def exclusionsOf(
      config: Config,
      defns: Seq[nir.Defn]
  ): Map[nir.Global, String] = {
    val patterns = config.compilerConfig.libraryExclusions.map { pattern =>
      val (cls, member) = pattern.split("#", 2) match {
        case Array(cls, member) => (cls, Some(member))
        case Array(cls)         => (cls, None)
      }
      def glob(text: String) =
        text.split("\\*", -1).map(java.util.regex.Pattern.quote).mkString(".*")
      (pattern, glob(cls).r, member.map(glob(_).r))
    }
    if (patterns.isEmpty) Map.empty
    else
      defns.flatMap { defn =>
        val memberName = defn.name match {
          case nir.Global.Member(_, sig) => Some(memberNameOf(sig))
          case _                         => None
        }
        patterns.collectFirst {
          case (pattern, cls, member)
              if cls.pattern.matcher(defn.name.top.id).matches() &&
                member.forall(m =>
                  memberName.exists(m.pattern.matcher(_).matches())
                ) =>
            defn.name -> s"excluded by libraryExclusions: $pattern"
        }
      }.toMap
  }

  private def memberNameOf(sig: nir.Sig): String = sig.unmangled match {
    case nir.Sig.Method(id, _, _) => id
    case nir.Sig.Field(id, _)     => id
    case nir.Sig.Ctor(_)          => "<init>"
    case nir.Sig.Clinit           => "<clinit>"
    case nir.Sig.Proxy(id, _)     => id
    case nir.Sig.Extern(id)       => id
    case nir.Sig.Generated(id)    => id
    case nir.Sig.Duplicate(of, _) => memberNameOf(of)
  }

  /** Symbols other units and programs may refer to: public members, class
   *  metadata, and private members used by public `@alwaysinline` bodies, which
   *  granular builds inline across units.
   */
  private def exported(
      lowered: Seq[nir.Defn],
      kept: Set[nir.Global]
  ): Set[nir.Global] = {
    def isPrivate(name: nir.Global) = name match {
      case nir.Global.Member(_, sig) => sig.isPrivate
      case _                         => false
    }
    val byName = lowered.map(defn => defn.name -> defn).toMap
    val visible = mutable.HashSet.empty[nir.Global]
    kept.foreach(name => if (!isPrivate(name)) visible += name)
    def isInlined(name: nir.Global) = byName.get(name).exists {
      case defn: nir.Defn.Define =>
        defn.attrs.inlineHint == nir.Attr.AlwaysInline
      case _ => false
    }
    var todo = visible.filter(isInlined).toList
    while (todo.nonEmpty) {
      val name = todo.head
      todo = todo.tail
      byName.get(name).foreach { defn =>
        referencesOf(defn).foreach { ref =>
          if (kept.contains(ref) && visible.add(ref) && isInlined(ref))
            todo ::= ref
        }
      }
    }
    visible.toSet
  }

  /** The entries of `unit`: jars by name, directories are all called alike. */
  def describe(unit: BuildUnit): String =
    unit.entries
      .map {
        case (entry, _) =>
          if (Files.isDirectory(entry)) entry.toString
          else entry.getFileName.toString
      }
      .mkString(", ")
}
