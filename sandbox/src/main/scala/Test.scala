import scala.scalanative.libc.stdlib
import scala.scalanative.runtime.Probe
import scala.scalanative.unsafe._

object Test {
  // nooptimize: LLVM turns 1 + f() into a loop otherwise
  @noinline @scala.scalanative.annotation.nooptimize
  def stackoverflow(): Int = 1 + stackoverflow()

  @noinline @scala.scalanative.annotation.nooptimize
  def soPrint(ps: java.io.PrintStream): Int = {
    ps.println("."); 1 + soPrint(ps)
  }

  def expectSO(name: String)(body: => Any): Unit = {
    try { body; println(s"$name: no error!") }
    catch {
      case _: StackOverflowError => println(s"$name: StackOverflowError caught")
    }
  }

  // Compare the walk with libunwind: the outermost frames must match
  def compare(name: String): Boolean = {
    val a = Probe.fp()
    val b = Probe.unw()
    // drop innermost frames (Probe.fp vs Probe.unw differ), compare from the outermost
    val n = math.min(a.length, b.length) - 2
    val ok = (1 to n).forall(i => a(a.length - i) == b(b.length - i))
    println(
      s"$name: fp=${a.length} libunwind=${b.length} ${if (ok && a.length == b.length) "MATCH"
        else "DIFF"}"
    )
    if (!ok || a.length != b.length) {
      val m = math.max(a.length, b.length)
      for (i <- 1 to m) {
        val x = if (i <= a.length) Probe.describe(a(a.length - i)) else "-"
        val y = if (i <= b.length) Probe.describe(b(b.length - i)) else "-"
        println(f"  -$i%2d fp: $x%-70s unw: $y")
      }
    }
    ok
  }

  @noinline def deep(d: Int, f: () => Unit): Int =
    if (d == 0) { f(); 0 }
    else { val r = deep(d - 1, f); r + 1 }

  var depthCounter = 0
  val cmp: CFuncPtr2[CVoidPtr, CVoidPtr, CInt] = (a: CVoidPtr, b: CVoidPtr) => {
    if (depthCounter == 0) {
      depthCounter += 1; deep(3, () => compare("qsort-callback"))
    }
    0
  }

  var frames = 0
  // The store after the call keeps LLVM from turning the recursion into a loop
  @noinline def createAt(d: Int, n: Int): Unit = {
    if (d > 0) createAt(d - 1, n)
    else {
      var i = 0; while (i < n) { if (new RuntimeException() ne null) i += 1 }
    }
    frames += 1
  }

  def bench(): Unit = {
    for (d <- Seq(1, 16, 64)) {
      val n = 20000
      createAt(d, n)
      var best = Double.MaxValue
      for (_ <- 1 to 7) {
        val t0 = System.nanoTime(); createAt(d, n);
        val t = (System.nanoTime() - t0).toDouble / n
        if (t < best) best = t
      }
      println(f"create depth=$d%-3d ${best}%.0f ns/exception")
    }
  }

  def main(args: Array[String]): Unit = {
    println(s"fp walk available: ${Probe.fpWalkAvailable}")
    val mode = args.headOption.getOrElse("all")
    if (mode == "all" || mode == "trace") {
      compare("main")
      deep(10, () => compare("deep10"))
      val t = new Thread((() => {
        compare("thread"); deep(10, () => compare("thread-deep10"))
      }): Runnable)
      t.start(); t.join()
      val arr = stackalloc[CInt](4)
      stdlib.qsort(arr, 4, 4, cmp)
    }
    if (mode == "all" || mode == "so") {
      expectSO("so-main")(stackoverflow())
      expectSO("so-main-2")(stackoverflow())
      val dn =
        new java.io.PrintStream(new java.io.FileOutputStream("/dev/null"))
      expectSO("so-println")(soPrint(dn))
      val t = new Thread((() => {
        expectSO("so-thread")(stackoverflow());
        expectSO("so-thread-println")(soPrint(dn))
      }): Runnable)
      t.start(); t.join()
    }
    if (mode == "all" || mode == "bench") bench()
  }
}
