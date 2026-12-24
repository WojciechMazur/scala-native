import java.util.concurrent.CountDownLatch
import scala.scalanative.unsafe._
import scala.util.control.NoStackTrace

final class Fast(val value: Int) extends RuntimeException with NoStackTrace
final class Slow(val value: Int) extends RuntimeException
final class Other extends RuntimeException with NoStackTrace

@extern object host {
  type Callback = CFuncPtr1[CInt, Unit]
  @name("ehb_through_c") def throughC(f: Callback, i: CInt): Unit = extern
  @name("ehb_through_destructor")
  def throughDestructor(f: Callback, i: CInt): Unit = extern
  @name("ehb_destructors") def destructors(): CInt = extern
  @name("ehb_rethrow") def rethrow(f: Callback, i: CInt): Unit = extern
  @name("ehb_catch_all") def catchAll(f: Callback, i: CInt): CInt = extern
  @name("ehb_seh_except") def sehExcept(f: Callback, i: CInt): CInt = extern
  @name("ehb_seh_finally") def sehFinally(f: Callback, i: CInt): Unit = extern
  @name("ehb_finallies") def finallies(): CInt = extern
  @name("ehb_uncaught") def uncaught(): CInt = extern
  @name("ehb_cxx_through_scala") def cxxThroughScala(f: Callback): CInt = extern
  @name("ehb_throw_int") def throwInt(): Unit = extern
}

object EhBench {
  @volatile var sink = 0
  private val shared = new Fast(7)

  // The write after the call prevents a loop or tail call
  @noinline def fast(d: Int, v: Int): Int =
    if (d <= 0) throw new Fast(v)
    else { val r = fast(d - 1, v); sink += 1; r }
  @noinline def slow(d: Int, v: Int): Int =
    if (d <= 0) throw new Slow(v)
    else { val r = slow(d - 1, v); sink += 1; r }
  @noinline def create(d: Int, v: Int): Int =
    if (d <= 0) new Slow(v).value
    else { val r = create(d - 1, v); sink += 1; r }
  @noinline def plain(d: Int, v: Int): Int =
    if (d <= 0) v
    else { val r = plain(d - 1, v); sink += 1; r }
  @noinline def reuse(d: Int): Int =
    if (d <= 0) throw shared
    else { val r = reuse(d - 1); sink += 1; r }
  @noinline def fin(d: Int, v: Int, acc: scala.Array[Int]): Int =
    if (d <= 0) throw new Fast(v)
    else
      try fin(d - 1, v, acc) + 1
      finally acc(0) += 1
  @noinline def rethrow(d: Int, v: Int): Int =
    if (d <= 0) throw new Fast(v)
    else
      try { val r = rethrow(d - 1, v); sink += 1; r }
      catch { case e: Fast => sink = d; throw e }
  @noinline def noThrow(v: Int): Int =
    try plain(0, v)
    catch { case e: Fast => -1 }

  def catching(f: Int => Int)(v: Int): Int =
    try f(v)
    catch { case e: Fast => e.value; case e: Slow => e.value }

  val cases: Seq[(String, Int => Int)] = Seq(
    "same method, no trace" -> ((v: Int) =>
      try { if (v != Int.MinValue) throw new Fast(v); 0 }
      catch { case e: Fast => e.value }
    ),
    "1 frame, no trace" -> catching(fast(0, _)),
    "10 frames, no trace" -> catching(fast(10, _)),
    "100 frames, no trace" -> catching(fast(100, _)),
    "10 frames, preallocated" -> catching(_ => reuse(10)),
    "1 frame, trace" -> catching(slow(0, _)),
    "10 frames, trace" -> catching(slow(10, _)),
    "100 frames, trace" -> catching(slow(100, _)),
    "create only, 1 frame" -> (create(0, _)),
    "create only, 10 frames" -> (create(10, _)),
    "create only, 100 frames" -> (create(100, _)),
    "10 finally" -> catching { v => fin(10, v, new scala.Array[Int](1)) },
    "100 finally" -> catching { v => fin(100, v, new scala.Array[Int](1)) },
    "10 rethrow" -> catching(rethrow(10, _)),
    "100 rethrow" -> catching(rethrow(100, _)),
    "try without throw" -> (noThrow(_)),
    "100 calls, no throw" -> (plain(100, _))
  )

  def loop(f: Int => Int, n: Int): Unit = {
    var i = 0
    var acc = 0
    while (i < n) { acc += f(i); i += 1 }
    sink = acc
  }

  // Median ns/op of `rounds` rounds of about 25 ms each
  def measure(f: Int => Int, rounds: Int = 3): (Double, Double, Double) = {
    var n = 1
    var elapsed = 0L
    while (elapsed < 10000000L) {
      n *= 2
      val t = System.nanoTime(); loop(f, n); elapsed = System.nanoTime() - t
    }
    val count = math.max(1, (n * 25e6 / elapsed).toInt)
    val times = Seq
      .fill(rounds) {
        val t = System.nanoTime(); loop(f, count)
        (System.nanoTime() - t).toDouble / count
      }
      .sorted
    (times(rounds / 2), times(0), times(rounds - 1))
  }

  // ns per throw on each thread while all of them throw
  def threads(count: Int, f: Int => Int): Double = {
    val perThread = 10000
    val runs = Seq
      .fill(3) {
        val ready = new CountDownLatch(count)
        val go = new CountDownLatch(1)
        val ts = Seq.fill(count)(new Thread(() => {
          ready.countDown(); go.await(); loop(f, perThread)
        }))
        ts.foreach(_.start())
        ready.await()
        val t = System.nanoTime()
        go.countDown()
        ts.foreach(_.join())
        (System.nanoTime() - t).toDouble / perThread
      }
      .sorted
    runs(1)
  }

  def bench(): Unit = {
    for ((name, f) <- cases) {
      val (med, min, max) = measure(f)
      println(f"$name%-28s $med%12.1f $min%12.1f $max%12.1f")
    }
    for (n <- Seq(1, 2, 4, 8)) {
      println(f"${s"$n threads, 10 frames"}%-28s ${threads(n, catching(fast(10, _)))}%12.1f")
      println(f"${s"$n threads, preallocated"}%-28s ${threads(n, catching(_ => reuse(10)))}%12.1f")
      println(f"${s"$n threads, trace"}%-28s ${threads(n, catching(slow(10, _)))}%12.1f")
    }
  }

  // Interop

  val throwing: host.Callback = (i: CInt) => throw new Fast(i)
  val nested: host.Callback = (i: CInt) => {
    host.throughDestructor(throwing, i)
  }
  val throwsInt: host.Callback = (_: CInt) =>
    try host.throwInt()
    catch { case t: Throwable => println("FAIL caught a C++ int"); throw t }

  var failures = 0
  def check(name: String)(cond: => Boolean): Unit = {
    val ok =
      try cond
      catch { case t: Throwable => println(s"  threw $t"); false }
    if (!ok) failures += 1
    println(s"${if (ok) "ok  " else "FAIL"} $name")
  }
  def caught(f: () => Unit): Int =
    try { f(); -1 }
    catch { case e: Fast => e.value }

  @noinline def overflow(i: Int): Int = { val r = overflow(i + 1); sink += 1; r }

  def interop(): Unit = {
    check("through C")(caught(() => host.throughC(throwing, 1)) == 1)
    check("through C++ destructor") {
      caught(() => host.throughDestructor(throwing, 2)) == 2 &&
      host.destructors() == 1
    }
    check("uncaught_exceptions is 0")(host.uncaught() == 0)
    check("C++ rethrow")(caught(() => host.rethrow(throwing, 3)) == 3)
    check("nested callbacks")(caught(() => host.rethrow(nested, 4)) == 4)
    check("C++ catch (...)")(host.catchAll(throwing, 5) == 1)
    check("__except")(host.sehExcept(throwing, 6) == 1)
    check("__finally") {
      caught(() => host.sehFinally(throwing, 7)) == 7 && host.finallies() == 1
    }
    check("C++ exception through Scala")(host.cxxThroughScala(throwsInt) == 42)
    check("uncaught_exceptions stays 0")(host.uncaught() == 0)
    check("GC pressure across host frames") {
      (0 until 20000).forall { i =>
        val garbage = new scala.Array[Byte](4096)
        caught(() => host.rethrow(nested, i)) == i && garbage.length == 4096
      }
    }
    check("stack overflow, 5 times") {
      (0 until 5).forall { _ =>
        try { overflow(0); false }
        catch { case _: StackOverflowError => true }
      }
    }
    check("floating point locals survive a throw") {
      (1 to 1000).forall { i =>
        val a = math.sqrt(i.toDouble); val b = a * 3; val c = b + a
        val v = catching(fast(3, _))(i)
        v == i && b == a * 3 && c == b + a
      }
    }
    println(s"failures: $failures")
    if (failures != 0) System.exit(1)
  }
}

object EhBenchMain {
  def main(args: scala.Array[String]): Unit = args.headOption match {
    case Some("interop")  => EhBench.interop()
    case Some("uncaught") => EhBench.slow(3, 1)
    case Some("uncaught-host") =>
      host.throughDestructor(EhBench.throwing, 1)
    case _ => EhBench.bench()
  }
}
