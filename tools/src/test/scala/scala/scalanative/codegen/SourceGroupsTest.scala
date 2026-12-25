package scala.scalanative
package codegen

import org.junit.Assert._
import org.junit.Test

class SourceGroupsTest {
  private def method(source: Int, name: String, size: Int): nir.Defn = {
    val pos = nir.SourcePosition(
      nir.SourceFile.Relative(s"pkg/Source$source.scala"),
      line = 1,
      column = 1
    )
    val insts = Seq.fill(size)(nir.Inst.Unreachable(nir.Next.None)(pos))
    nir.Defn.Define(
      nir.Attrs.None,
      nir.Global
        .Top(s"pkg.Source$source")
        .member(nir.Sig.Method(name, Seq(nir.Type.Unit))),
      nir.Type.Function(Nil, nir.Type.Unit),
      insts
    )(pos)
  }

  private def sources(count: Int, size: Int) =
    (0 until count).flatMap(i =>
      Seq(method(i, "first", size), method(i, "second", size))
    )

  private def groupsBySource(defns: Seq[nir.Defn]): Map[String, Set[String]] =
    SourceGroups(defns).toSeq
      .flatMap {
        case (group, defns) => defns.map(SourceGroups.sourceOf(_) -> group)
      }
      .groupBy(_._1)
      .map { case (source, groups) => source -> groups.map(_._2).toSet }

  @Test def smallProgramsAreOneGroup(): Unit =
    assertEquals(1, SourceGroups(sources(count = 10, size = 10)).size)

  @Test def sourcesAreNotSplit(): Unit = {
    val groups = groupsBySource(sources(count = 200, size = 1000))
    assertEquals(200, groups.size)
    assertTrue(groups.values.toSet.size > 1)
    groups.foreach { case (source, in) => assertEquals(source, 1, in.size) }
  }

  @Test def editsKeepTheGroupsOfSources(): Unit = {
    val defns = sources(count = 200, size = 1000)
    val before = groupsBySource(defns)
    val edited = defns ++ Seq(method(3, "added", 50), method(1000, "a", 50))
    val after = groupsBySource(edited)
    assertEquals(before, after - "pkg/Source1000.scala")
  }

  @Test def groupsAreEven(): Unit = {
    val groups = SourceGroups(sources(count = 2000, size = 200)).values
    val average = groups.map(_.size).sum / groups.size
    groups.foreach(group => assertTrue(group.size < 2 * average))
  }

  @Test def numberOfGroupsIsLimited(): Unit = {
    assertEquals(1, SourceGroups.groupsOf(0))
    assertEquals(128, SourceGroups.groupsOf(Long.MaxValue))
  }
}
