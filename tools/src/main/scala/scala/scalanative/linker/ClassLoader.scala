package scala.scalanative
package linker

import scala.collection.mutable

import scala.scalanative.build.Logger
import scalanative.io.VirtualDirectory
import scalanative.util.Scope

sealed abstract class ClassLoader {

  def classesWithEntryPoints: Iterable[nir.Global.Top]

  def definedServicesProviders: Map[nir.Global.Top, Iterable[nir.Global.Top]]

  def load(global: nir.Global.Top): Option[Seq[nir.Defn]]

  /** This loader remembering what it loaded, for as long as the returned loader
   *  is used: class paths do not keep loaded definitions.
   */
  def remembering: ClassLoader = new ClassLoader.Remembering(this)

  /** Whether the class is compiled apart, by a library unit: its methods are
   *  known by their signatures only, see `ClassLoader.signature`.
   */
  def isCompiledApart(cls: nir.Global.Top): Boolean = false

  /** Whether code not loaded here may extend the class. False only for the own
   *  types of a program linked with library units.
   */
  def isOpen(cls: nir.Global.Top): Boolean = true

}

object ClassLoader {

  /** Whether code outside the class depends on the body of `defn`, not only on
   *  its signature: methods inlined everywhere, evaluated when linking or of C
   *  symbols, and empty constructors, which let modules be allocated
   *  statically.
   */
  private[scalanative] def needsBody(defn: nir.Defn.Define): Boolean = {
    val attrs = defn.attrs
    attrs.isExtern || defn.name.sig.isExtern || attrs.isLinktimeResolved ||
      attrs.inlineHint == nir.Attr.AlwaysInline ||
      (defn.name.sig.isCtor && defn.insts.size == 2)
  }

  /** `defn` as seen by code compiled apart from it. */
  private def signature(defn: nir.Defn): nir.Defn = defn match {
    case defn: nir.Defn.Define if !needsBody(defn) =>
      defn.copy(insts = Nil)(defn.pos)
    case defn => defn
  }

  /** What a program is linked from: its own classes and the signatures of the
   *  classes `compiledApart`.
   */
  private[scalanative] final class OfProgram(
      underlying: ClassLoader,
      compiledApart: Set[nir.Global.Top]
  ) extends ClassLoader {
    override def isCompiledApart(cls: nir.Global.Top): Boolean =
      compiledApart.contains(cls)
    override def isOpen(cls: nir.Global.Top): Boolean = isCompiledApart(cls)
    def classesWithEntryPoints: Iterable[nir.Global.Top] =
      underlying.classesWithEntryPoints
    def definedServicesProviders
        : Map[nir.Global.Top, Iterable[nir.Global.Top]] =
      underlying.definedServicesProviders
    def load(global: nir.Global.Top): Option[Seq[nir.Defn]] = {
      val defns = underlying.load(global)
      if (isCompiledApart(global)) defns.map(_.map(signature)) else defns
    }
  }

  /** What a library unit is compiled from, see `build.units.UnitCompile`: its
   *  `owned` classes and the signatures of its `dependencies`. No other class
   *  exists, whatever else the program has on the classpath.
   */
  private[scalanative] final class OfUnit(
      underlying: ClassLoader,
      owned: nir.Global.Top => Boolean,
      dependencies: nir.Global.Top => Boolean,
      val definedServicesProviders: Map[
        nir.Global.Top,
        Iterable[nir.Global.Top]
      ]
  ) extends ClassLoader {
    lazy val classesWithEntryPoints: Iterable[nir.Global.Top] =
      underlying.classesWithEntryPoints.filter(owned)

    def load(global: nir.Global.Top): Option[Seq[nir.Defn]] =
      if (owned(global)) underlying.load(global)
      else if (dependencies(global))
        underlying.load(global).map(_.map(signature))
      else None
  }

  def fromDisk(config: build.Config)(implicit in: Scope): ClassLoader =
    build.store.BuildCache.open(config) match {
      // Granular builds load classes from the libraries derived from the
      // classpath, see build.units.Library
      case Some(cache) =>
        try {
          val libraries = build.units.Libraries.open(config, cache)
          new FromDisk(libraries.map {
            case (_, library) => ClassPath(library)
          })
        } finally cache.close()
      case None =>
        val classpath = config.classPath.map { path =>
          ClassPath(VirtualDirectory.real(path), config.logger)
        }
        new FromDisk(classpath)
    }

  def fromMemory(defns: Seq[nir.Defn]): ClassLoader =
    new FromMemory(defns)

  final class FromDisk(classpath: Seq[ClassPath]) extends ClassLoader {
    lazy val classesWithEntryPoints: Iterable[nir.Global.Top] = {
      classpath.flatMap(_.classesWithEntryPoints)
    }
    lazy val definedServicesProviders
        : Map[nir.Global.Top, Iterable[nir.Global.Top]] =
      // Providers of a service from every classpath entry, in their order
      classpath
        .flatMap(_.definedServicesProviders)
        .groupBy(_._1)
        .map { case (name, found) => name -> found.flatMap(_._2).distinct }

    def load(global: nir.Global.Top): Option[Seq[nir.Defn]] =
      classpath.collectFirst {
        case path if path.contains(global) =>
          path.load(global)
      }.flatten
  }

  private final class Remembering(underlying: ClassLoader) extends ClassLoader {
    override def isCompiledApart(cls: nir.Global.Top): Boolean =
      underlying.isCompiledApart(cls)
    override def isOpen(cls: nir.Global.Top): Boolean = underlying.isOpen(cls)
    private val loaded =
      new java.util.concurrent.ConcurrentHashMap[nir.Global.Top, Option[
        Seq[nir.Defn]
      ]]

    def classesWithEntryPoints: Iterable[nir.Global.Top] =
      underlying.classesWithEntryPoints
    def definedServicesProviders
        : Map[nir.Global.Top, Iterable[nir.Global.Top]] =
      underlying.definedServicesProviders
    def load(global: nir.Global.Top): Option[Seq[nir.Defn]] =
      loaded.computeIfAbsent(global, underlying.load(_))
  }

  final class FromMemory(
      defns: Seq[nir.Defn],
      compiledApart: Set[nir.Global.Top] = Set.empty
  ) extends ClassLoader {
    override def isCompiledApart(cls: nir.Global.Top): Boolean =
      compiledApart.contains(cls)
    override def isOpen(cls: nir.Global.Top): Boolean =
      compiledApart.isEmpty || isCompiledApart(cls)

    private val scopes = {
      val out =
        mutable.Map.empty[nir.Global.Top, mutable.UnrolledBuffer[nir.Defn]]
      defns.foreach { defn =>
        val owner = defn.name.top
        val buf =
          out.getOrElseUpdate(owner, mutable.UnrolledBuffer.empty[nir.Defn])
        buf += defn
      }
      out
    }

    lazy val classesWithEntryPoints: Iterable[nir.Global.Top] = {
      scopes.filter {
        case (_, defns) => defns.exists(_.isEntryPoint)
      }.keySet
    }

    def definedServicesProviders
        : Map[nir.Global.Top, Iterable[nir.Global.Top]] =
      Map.empty

    def load(global: nir.Global.Top): Option[Seq[nir.Defn]] =
      scopes.get(global).map(_.toSeq)

  }

}
