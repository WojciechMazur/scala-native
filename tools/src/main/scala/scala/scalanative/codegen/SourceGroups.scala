package scala.scalanative
package codegen

import java.nio.charset.StandardCharsets

import scala.util.hashing.MurmurHash3

/** Splits definitions into groups of about the same size, one IR file each: a
 *  process of clang per source file costs more than it compiles, and one big
 *  file is compiled by a single thread.
 *
 *  The group of a source depends only on its name and the number of groups,
 *  which changes when the code doubles or halves. An edit so changes one group.
 *  The definitions of a source are never split: Darwin's linker drops debug
 *  information when object files share a source, see CodeGen.emit.
 */
private[codegen] object SourceGroups {
  // Instructions of a group compiled in a fraction of a second at -O0
  private final val GroupWeight = 16 * 1024
  private final val MaxGroups = 128

  /** The source of `defn`, or its class when it has none. */
  def sourceOf(defn: nir.Defn): String = defn.pos.source match {
    case nir.SourceFile.Relative(path) => path
    case _                             => defn.name.top.id
  }

  /** Groups `defns`, by names unique for the group and number of groups. */
  def apply(defns: Seq[nir.Defn]): Map[String, Seq[nir.Defn]] = {
    val count = groupsOf(weightOf(defns))
    defns.groupBy { defn =>
      val source = sourceOf(defn).getBytes(StandardCharsets.UTF_8)
      s"group-${MurmurHash3.bytesHash(source) & (count - 1)}-of-$count"
    }
  }

  private[codegen] def groupsOf(weight: Long): Int = {
    var count = 1
    while (count < MaxGroups && count.toLong * GroupWeight < weight) count *= 2
    count
  }

  def weightOf(defns: Seq[nir.Defn]): Long =
    defns.iterator.map(weightOf(_)).sum

  private def weightOf(defn: nir.Defn): Long = defn match {
    case defn: nir.Defn.Define => defn.insts.size + 4L
    case _                     => 1L
  }
}
