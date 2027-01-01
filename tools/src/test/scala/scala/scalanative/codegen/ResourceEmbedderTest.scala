package scala.scalanative
package codegen

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.junit.Assert._
import org.junit.{After, Test}

import scala.scalanative.build.{
  BuildException, Config, Logger, NativeConfig, ResourceMergeStrategy
}

import ResourceMergeStrategy._

class ResourceEmbedderTest {
  private val tmp = Files.createTempDirectory("resource-embedder-test")

  @After def cleanup(): Unit = build.IO.deleteRecursive(tmp)

  private def entry(files: (String, String)*): Path =
    binaryEntry(files.map {
      case (name, content) => name -> content.getBytes(UTF_8)
    }: _*)

  private def binaryEntry(files: (String, Array[Byte])*): Path = {
    val dir = Files.createTempDirectory(tmp, "entry")
    files.foreach {
      case (name, content) => build.IO.write(dir.resolve(name), content)
    }
    dir
  }

  private def array(defns: Seq[nir.Defn.Var], name: String): Seq[nir.Val] =
    defns
      .collectFirst {
        case nir.Defn.Var(
              _,
              nir.Global.Member(_, sig),
              _,
              nir.Val.Const(nir.Val.ArrayValue(_, values))
            ) if sig == nir.Sig.Extern(name).mangled =>
          values
      }
      .getOrElse(throw new AssertionError(s"$name not found"))

  /** The embedded bytes, checked against the lengths next to them. */
  private def bytes(
      defns: Seq[nir.Defn.Var],
      name: String
  ): Seq[Array[Byte]] = {
    val values = array(defns, name).map {
      case nir.Val.Const(nir.Val.ByteString(bytes)) => bytes
      case other => throw new MatchError(other)
    }
    assertEquals(
      values.map(v => nir.Val.Int(v.length)),
      array(defns, name + "_lengths")
    )
    values
  }

  private def embedBytes(classpath: Path*)(
      rules: (String, ResourceMergeStrategy)*
  ): Seq[(String, Array[Byte])] = {
    val defns = ResourceEmbedder(
      Config.empty
        .withClassPath(classpath)
        .withLogger(Logger.nullLogger)
        .withCompilerConfig(
          NativeConfig.empty
            .withEmbedResources(true)
            .withResourceMergeStrategies(rules)
        )
    )
    bytes(defns, "__scala_native_resources_all_path")
      .map(new String(_, UTF_8))
      .zip(bytes(defns, "__scala_native_resources_all_content"))
  }

  private def embed(classpath: Path*)(
      rules: (String, ResourceMergeStrategy)*
  ): Seq[(String, String)] =
    embedBytes(classpath: _*)(rules: _*).map {
      case (path, content) => path -> new String(content, UTF_8)
    }

  private lazy val a = entry("x.conf" -> "a", "dir/x.conf" -> "same")
  private lazy val b = entry("x.conf" -> "b\n", "dir/x.conf" -> "same")
  private lazy val c = entry("x.conf" -> "c")

  private def topLevel(rules: (String, ResourceMergeStrategy)*) =
    embed(a, b, c)(rules: _*).collect { case ("/x.conf", v) => v }

  @Test def keepsAllByDefault(): Unit =
    assertEquals(Seq("a", "b\n", "c"), topLevel())

  @Test def repeatedClasspathEntryIsUsedOnce(): Unit =
    assertEquals(Seq("/x.conf" -> "c"), embed(c, c)())

  @Test def selectsCopy(): Unit = {
    assertEquals(Seq("a"), topLevel("**" -> first))
    assertEquals(Seq("c"), topLevel("**" -> last))
  }

  @Test def concatenatesOnSeparateLines(): Unit =
    assertEquals(Seq("a\nb\nc"), topLevel("**" -> concat))

  @Test def usesFirstMatchingRule(): Unit = {
    assertEquals(Seq("c"), topLevel("*.conf" -> last, "**" -> first))
    assertEquals(Seq("c"), topLevel("/x.conf" -> last, "**" -> first))
    assertEquals(Seq("a"), topLevel("dir/*" -> last, "**" -> first))
  }

  @Test def deduplicateRequiresSameContent(): Unit = {
    assertEquals(
      Seq("same"),
      embed(a, b)("dir/*" -> deduplicate).collect {
        case ("/dir/x.conf", v) => v
      }
    )
    val e = assertThrows(
      classOf[BuildException],
      () => { embed(a, b)("**" -> deduplicate); () }
    )
    assertTrue(e.getMessage(), e.getMessage().contains(s"/x.conf: [$a, $b]"))
    assertFalse(e.getMessage(), e.getMessage().contains("/dir/x.conf"))
  }

  @Test def embedsAnyContent(): Unit = {
    val contents = Seq(
      "all-bytes" -> Array.tabulate(512)(_.toByte),
      "empty" -> Array.emptyByteArray,
      "nul" -> Array[Byte](0),
      "nul-at-end" -> Array[Byte](1, 0),
      "large" -> Array.tabulate(3 << 20)(i => (i * 31 >> 3).toByte)
    )
    val embedded = embedBytes(binaryEntry(contents: _*))().toMap
    assertEquals(contents.size, embedded.size)
    contents.foreach {
      case (name, content) =>
        assertArrayEquals(name, content, embedded("/" + name))
    }
  }

  // Incremental builds compare the hashes of definitions
  @Test def hashDependsOnContent(): Unit = {
    def hash(content: String) =
      nir.Val.ByteString(content.getBytes(UTF_8)).hashCode
    assertEquals(hash("Aa"), hash("Aa"))
    assertNotEquals(hash("Aa"), hash("BB"))
  }

  @Test def strategiesByName(): Unit = {
    values.foreach(s => assertEquals(s, ResourceMergeStrategy(s.name)))
    assertThrows(
      classOf[IllegalArgumentException],
      () => { ResourceMergeStrategy("unknown"); () }
    )
  }
}
