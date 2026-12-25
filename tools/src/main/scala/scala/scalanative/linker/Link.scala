package scala.scalanative
package linker

import scalanative.util.Scope

/** Library units a program is linked with, compiled apart from it.
 *
 *  @param classes
 *    classes of the units
 *  @param dynsigs
 *    signatures of the structural calls of the units
 *  @param enums
 *    enum classes of the units, see LinkedEnums
 *  @param methodsOf
 *    public methods of the units a structural call of a signature may reach
 */
private[scalanative] final class CompiledLibraries(
    val classes: Set[nir.Global.Top],
    val dynsigs: Set[nir.Sig],
    val enums: Set[nir.Global.Top],
    val methodsOf: nir.Sig => Seq[nir.Global.Member]
)

private[scalanative] object CompiledLibraries {
  val None =
    new CompiledLibraries(Set.empty, Set.empty, Set.empty, _ => Nil)
}

object Link {

  /** Load all clases and methods reachable from the entry points. */
  def apply(config: build.Config, entries: Seq[nir.Global])(implicit
      scope: Scope
  ): ReachabilityAnalysis =
    Reach(config, entries, ClassLoader.fromDisk(config))

  /** Load all classes and methods reachable from the entry points, without
   *  entering the methods of `libraries`.
   */
  private[scalanative] def apply(
      config: build.Config,
      entries: Seq[nir.Global],
      libraries: CompiledLibraries
  )(implicit scope: Scope): ReachabilityAnalysis = {
    val loader = ClassLoader.fromDisk(config)
    Reach(
      config,
      entries,
      if (libraries.classes.isEmpty) loader
      else new ClassLoader.OfProgram(loader, libraries.classes),
      libraries = libraries
    )
  }

  /** Run reachability analysis on already loaded methods. */
  def apply(
      config: build.Config,
      entries: Seq[nir.Global],
      defns: Seq[nir.Defn]
  ): ReachabilityAnalysis =
    Reach(config, entries, ClassLoader.fromMemory(defns))

  private[scalanative] def apply(
      config: build.Config,
      entries: Seq[nir.Global],
      defns: Seq[nir.Defn],
      libraries: CompiledLibraries
  ): ReachabilityAnalysis =
    Reach(
      config,
      entries,
      new ClassLoader.FromMemory(defns, libraries.classes),
      libraries = libraries
    )

}
