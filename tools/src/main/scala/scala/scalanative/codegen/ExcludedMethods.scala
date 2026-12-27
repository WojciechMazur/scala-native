package scala.scalanative
package codegen

import scala.collection.mutable

import scala.scalanative.linker.{Class, ReachabilityAnalysis}

/** Methods left out of libraries compiled apart, see `build.units.UnitCompile`.
 *  Referring to one is an error, except in the metadata of a class: its slots
 *  call a trap instead.
 */
private[scalanative] object ExcludedMethods {

  /** Called instead of excluded methods, see excludedMethod.c */
  val Trap: nir.Defn.Declare = {
    implicit val pos: nir.SourcePosition = nir.SourcePosition.NoPosition
    nir.Defn.Declare(
      nir.Attrs.None.withIsExtern(true),
      nir.Global
        .Top("__")
        .member(nir.Sig.Extern("scalanative_excluded_method")),
      nir.Type.Function(Nil, nir.Type.Unit)
    )
  }

  /** Whether `defn` holds tables of a class, not generated code such as module
   *  accessors.
   */
  def isMetadata(defn: nir.Defn): Boolean = defn match {
    case _: nir.Defn.Var | _: nir.Defn.Const =>
      defn.name match {
        case nir.Global.Member(_, sig) => sig.isGenerated
        case _                         => false
      }
    case _ => false
  }

  def isMethod(name: nir.Global): Boolean = name match {
    case nir.Global.Member(_, sig) => sig.isMethod || sig.isCtor
    case _                         => false
  }

  /** Symbols a lowered definition refers to. */
  def referencesOf(defn: nir.Defn): Set[nir.Global] = {
    val found = mutable.HashSet.empty[nir.Global]
    val traverse = new nir.Traverse {
      override def onVal(value: nir.Val): Unit = {
        value match {
          case nir.Val.Global(name, _) if name != defn.name => found += name
          case _                                            => ()
        }
        super.onVal(value)
      }
    }
    traverse.onDefn(defn)
    found.toSet
  }

  /** The metadata `defn` calling the trap instead of `methods`. */
  def withTraps(defn: nir.Defn, methods: Set[nir.Global]): nir.Defn = {
    def rewrite(value: nir.Val): nir.Val = value match {
      case nir.Val.Global(name, _) if methods.contains(name) =>
        nir.Val.Global(Trap.name, nir.Type.Ptr)
      case nir.Val.StructValue(values) =>
        nir.Val.StructValue(values.map(rewrite))
      case nir.Val.ArrayValue(ty, values) =>
        nir.Val.ArrayValue(ty, values.map(rewrite))
      case nir.Val.Const(value) => nir.Val.Const(rewrite(value))
      case value                => value
    }
    defn match {
      case defn @ nir.Defn.Var(attrs, name, ty, rhs) =>
        nir.Defn.Var(attrs, name, ty, rewrite(rhs))(defn.pos)
      case defn @ nir.Defn.Const(attrs, name, ty, rhs) =>
        nir.Defn.Const(attrs, name, ty, rewrite(rhs))(defn.pos)
      case defn => defn
    }
  }

  /** The lowered definitions `defns` of a program without references to the
   *  `excluded` definitions of its libraries. Fails when program code refers to
   *  one, or calls it on an instance of a class.
   *
   *  @param excluded
   *    descriptions of the excluded definitions, for the error
   */
  def link(
      analysis: ReachabilityAnalysis.Result,
      defns: Seq[nir.Defn],
      excluded: Map[nir.Global, String]
  ): Seq[nir.Defn] = if (excluded.isEmpty) defns
  else {
    val reached = mutable.Set.empty[nir.Global]
    analysis.infos.valuesIterator.foreach {
      case cls: Class =>
        reached ++= cls.calls.iterator
          .flatMap(cls.resolve(_))
          .filter(excluded.contains)
      case _ => ()
    }
    val linked = defns.map { defn =>
      val refs = referencesOf(defn).filter(excluded.contains)
      if (refs.isEmpty) defn
      else {
        val (trapped, others) =
          if (isMetadata(defn)) refs.partition(isMethod)
          else (Set.empty[nir.Global], refs)
        reached ++= others
        if (trapped.isEmpty) defn else withTraps(defn, trapped)
      }
    }
    if (reached.nonEmpty)
      throw new build.BuildException(
        reached.toSeq
          .sortBy(_.mangle)
          .map(name => s"  ${name.show} in ${excluded(name)}")
          .mkString(
            s"Found ${reached.size} definitions left out of libraries compiled apart:\n",
            "\n",
            ""
          )
      )
    linked
  }
}
