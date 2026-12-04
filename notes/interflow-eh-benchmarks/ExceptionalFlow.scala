package ehbench

import java.util.concurrent.TimeUnit
import microbench.*
import scala.util.{Try, Success, Failure, Using, boundary}
import scala.util.boundary.break
import scala.util.control.Breaks
import scala.util.control.NonFatal

/* Patterns of scala-native/scala-native#1513: code whose control flow goes
 * through exception handlers. Each benchmark has a hand-written counterpart
 * without handlers (suffix `Baseline`) showing what an ideal optimizer gives.
 */
object Helpers {
  final class Resource(var acc: Int) extends AutoCloseable {
    var closed = 0
    def use(x: Int): Int = { acc += x; acc }
    def close(): Unit = closed += 1
  }

  final class Counter {
    private var n = 0L
    def inc(x: Int): Unit = synchronized { n += x }
    def get: Long = synchronized(n)
  }

  final class PlainCounter {
    private var n = 0L
    def inc(x: Int): Unit = n += x
    def get: Long = n
  }

  def checked(x: Int): Int = {
    if (x < 0) throw new IllegalArgumentException("negative")
    x
  }

  def safeDiv(a: Int, b: Int): Int =
    try a / b
    catch { case _: ArithmeticException => 0 }

  def withFinally(xs: Array[Int], r: Resource): Int = {
    var sum = 0
    try {
      var i = 0
      while (i < xs.length) { sum += r.use(xs(i)); i += 1 }
    } finally r.close()
    sum
  }

  inline def parsePositive(x: Int): Int =
    if (x >= 0) x else throw new NumberFormatException("negative")
}

@State(Scope.Thread)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
class ExceptionalFlow {
  import Helpers.*

  @Param(Array("1024")) var size: Int = 0
  private var ints: Array[Int] = _
  private var mixed: Array[Int] = _
  private var nonZero: Array[Int] = _
  private var target: Int = 0

  @Setup(Level.Trial) def setup(): Unit = {
    ints = Array.tabulate(size)(i => ((i * 31) ^ (i >>> 3)) & 0xffff)
    // every 16th element is negative: the exceptional path is taken regularly
    mixed = Array.tabulate(size)(i => if (i % 16 == 15) -i else i)
    nonZero = Array.tabulate(size)(i => (i % 7) + 1)
    target = ints(size - 1) + 0x10000 // never found: full scan
  }

  // 1. Non-local return / boundary-break out of a closure
  private def indexOfBoundary(xs: Array[Int], x: Int): Int =
    boundary {
      var i = 0
      while (i < xs.length) {
        if (xs(i) == x) break(i)
        i += 1
      }
      -1
    }

  private def indexOfForeachBoundary(xs: Array[Int], x: Int): Int =
    boundary {
      (0 until xs.length).foreach { i => if (xs(i) == x) break(i) }
      -1
    }

  private def indexOfBaseline(xs: Array[Int], x: Int): Int = {
    var i = 0
    while (i < xs.length) {
      if (xs(i) == x) return i
      i += 1
    }
    -1
  }

  @Benchmark def boundaryWhile(): Int = indexOfBoundary(ints, target)
  @Benchmark def boundaryForeach(): Int = indexOfForeachBoundary(ints, target)
  @Benchmark def boundaryBaseline(): Int = indexOfBaseline(ints, target)

  // boundary taken on every call: the break itself is the hot path
  @Benchmark def boundaryTaken(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      sum += boundary[Int] {
        if (ints(i) >= 0) break(ints(i))
        0
      }
      i += 1
    }
    sum
  }

  // 2. scala.util.Try
  @Benchmark def tryNoThrow(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      sum += Try(ints(i) + 1).getOrElse(0)
      i += 1
    }
    sum
  }

  @Benchmark def tryMapChain(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      Try(ints(i)).map(_ + 1).filter(_ >= 0) match {
        case Success(v) => sum += v
        case Failure(_) => sum -= 1
      }
      i += 1
    }
    sum
  }

  @Benchmark def tryThrowing(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      sum += Try(checked(mixed(i))).getOrElse(-1)
      i += 1
    }
    sum
  }

  @Benchmark def tryBaseline(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      sum += ints(i) + 1
      i += 1
    }
    sum
  }

  // 3. scala.util.control.Breaks
  @Benchmark def breaks(): Int = {
    var sum = 0
    val b = new Breaks
    b.breakable {
      var i = 0
      while (i < size) {
        if (ints(i) == target) b.break()
        sum += ints(i)
        i += 1
      }
    }
    sum
  }

  @Benchmark def breaksNested(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      Breaks.breakable {
        if (ints(i) == target) Breaks.break()
        sum += ints(i)
      }
      i += 1
    }
    sum
  }

  // 4. Resource management: try/finally, Using
  @Benchmark def tryFinallyLoop(): Int = {
    val r = new Resource(1)
    withFinally(ints, r) + r.closed
  }

  @Benchmark def tryFinallyPerElement(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      val r = new Resource(i)
      try sum += r.use(ints(i))
      finally r.close()
      i += 1
    }
    sum
  }

  @Benchmark def usingResource(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      sum += Using.resource(new Resource(i))(_.use(ints(i)))
      i += 1
    }
    sum
  }

  @Benchmark def usingManager(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      sum += Using.Manager { use =>
        val a = use(new Resource(i))
        a.use(ints(i))
      }.get
      i += 1
    }
    sum
  }

  @Benchmark def resourceBaseline(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      val r = new Resource(i)
      sum += r.use(ints(i))
      r.close()
      i += 1
    }
    sum
  }

  // 5. Handlers in small callees and exceptions caught where they are thrown
  @Benchmark def catchInCallee(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      sum += safeDiv(ints(i), nonZero(i))
      i += 1
    }
    sum
  }

  @Benchmark def catchInCalleeBaseline(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      sum += ints(i) / nonZero(i)
      i += 1
    }
    sum
  }

  @Benchmark def throwAndCatchLocal(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      try sum += checked(mixed(i))
      catch { case _: IllegalArgumentException => sum -= 1 }
      i += 1
    }
    sum
  }

  @Benchmark def throwAndCatchInlined(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      try sum += parsePositive(mixed(i))
      catch { case NonFatal(_) => sum -= 1 }
      i += 1
    }
    sum
  }

  @Benchmark def throwAndCatchBaseline(): Int = {
    var sum = 0
    var i = 0
    while (i < size) {
      val x = mixed(i)
      if (x >= 0) sum += x else sum -= 1
      i += 1
    }
    sum
  }

  // 6. synchronized (monitor enter/exit with a handler)
  @Benchmark def synchronizedCounter(): Long = {
    val c = new Counter
    var i = 0
    while (i < size) { c.inc(ints(i)); i += 1 }
    c.get
  }

  @Benchmark def synchronizedBaseline(): Long = {
    val c = new PlainCounter
    var i = 0
    while (i < size) { c.inc(ints(i)); i += 1 }
    c.get
  }
}
