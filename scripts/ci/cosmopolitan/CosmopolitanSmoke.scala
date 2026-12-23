import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

import scala.scalanative.libc.stdio
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** Smoke test of a Cosmopolitan fat (APE) binary, run on every CPU and OS it
 *  targets. Usage: `smoke <expected os.arch>`
 */
object CosmopolitanSmoke {
  private var failures = 0
  private def check(name: String, ok: Boolean, details: => Any): Unit = {
    println(s"${if (ok) "ok  " else "FAIL"} $name: $details")
    if (!ok) failures += 1
  }

  def main(args: Array[String]): Unit = {
    val arch = System.getProperty("os.arch")
    check("os.arch", args.headOption.forall(_ == arch), arch)
    println(s"     os.name = ${System.getProperty("os.name")}")

    // Frame names come from the symbol table, file:line from the DWARF of
    // the per-architecture sidecar (.com.dbg / .aarch64.elf)
    val frames = new Exception("boom").getStackTrace.toList
    val main = frames.find(_.getMethodName == "main")
    check(
      "stack trace",
      main.exists(f =>
        f.getClassName.startsWith("CosmopolitanSmoke") &&
          f.getFileName == "CosmopolitanSmoke.scala" &&
          f.getLineNumber > 0
      ),
      frames.take(3).mkString(" <- ")
    )

    // More than 8 integer and 8 floating point arguments use the overflow area
    // of both the SysV and AAPCS64 va_list
    Zone.acquire { implicit z =>
      val buf = alloc[Byte](512)
      stdio.vsnprintf(
        buf,
        512,
        c"%d %d %d %d %d %d %d %d %d %d|%.1f %.1f %.1f %.1f %.1f %.1f %.1f %.1f %.1f %.1f|%s %ld",
        toCVarArgList(
          1,
          2,
          3,
          4,
          5,
          6,
          7,
          8,
          9,
          10,
          1.5,
          2.5,
          3.5,
          4.5,
          5.5,
          6.5,
          7.5,
          8.5,
          9.5,
          10.5,
          c"str",
          Long.MaxValue
        )
      )
      val out = fromCString(buf)
      check(
        "CVarArgList",
        out == "1 2 3 4 5 6 7 8 9 10|1.5 2.5 3.5 4.5 5.5 6.5 7.5 8.5 9.5 10.5|str 9223372036854775807",
        out
      )
    }

    // GC with allocating threads: survivors must stay intact
    var keep: List[String] = Nil
    for (round <- 1 to 20) {
      val xs = Array.tabulate(100000)(i => s"item-$round-$i")
      keep = xs(round) :: keep
    }
    val counter = new AtomicLong
    val threads = (1 to 4).map { _ =>
      new Thread(() => {
        var acc: List[Array[Int]] = Nil
        (1 to 100000).foreach { i =>
          counter.incrementAndGet()
          acc = Array.fill(16)(i) :: (if (i % 1000 == 0) Nil else acc)
        }
      })
    }
    threads.foreach(_.start())
    threads.foreach(_.join())
    System.gc()
    check(
      "GC and threads",
      counter.get == 400000 && keep.zipWithIndex.forall {
        case (s, i) =>
          s == s"item-${20 - i}-${20 - i}"
      },
      s"counter = ${counter.get}"
    )

    @noinline def thrower(n: Int): Int =
      if (n == 0) throw new IllegalStateException("thrown") else thrower(n - 1)
    var caught, finallyRuns = 0
    for (_ <- 1 to 100)
      try thrower(10)
      catch { case _: IllegalStateException => caught += 1 }
      finally finallyRuns += 1
    check("exceptions", caught == 100 && finallyRuns == 100, caught)

    // Virtual threads parked in between resume on any carrier: thread-local
    // state of the C library and the runtime has to be the carrier's
    val moved = new AtomicLong
    val finished = new AtomicLong
    def carrier(): String = Thread.currentThread().toString.split('@').last
    val virtuals = (1 to 200).map { n =>
      Thread
        .ofVirtual()
        .start(() => {
          var last = carrier()
          (1 to 20).foreach { i =>
            if (i % 5 == 0) Thread.sleep(1) else Thread.`yield`()
            try thrower(n % 5)
            catch { case _: IllegalStateException => () }
            val now = carrier()
            if (now != last) moved.incrementAndGet()
            last = now
          }
          finished.incrementAndGet()
        })
    }
    virtuals.foreach(_.join())
    check(
      "virtual threads",
      finished.get == 200 &&
        (moved.get > 0 || Runtime.getRuntime().availableProcessors() == 1),
      s"finished = ${finished.get}, carrier changes = ${moved.get}"
    )

    val tmp = Files.createTempFile("sn-cosmo", ".txt")
    Files.write(tmp, "APE".getBytes("UTF-8"))
    val read = new String(Files.readAllBytes(tmp), "UTF-8")
    Files.delete(tmp)
    check("file I/O", read == "APE", tmp)

    if (failures > 0) System.exit(1)
  }
}
