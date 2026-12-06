// Reproducer for the SafepointInCatchAllFrameTest / ContinuationsTest timeouts:
// a thread collecting in a loop leaves an allocating mutator almost no time to
// run, so a fixed amount of mutator work takes time proportional to the cost of
// a collection (live heap size, emulation) instead of to the work itself.
// usage: <bin> [liveMB=64] [iterations=2000000] [timeoutSeconds=120]
import java.util.concurrent.atomic.AtomicLong

object Test {
  @volatile private var live: Array[Array[AnyRef]] = _
  @volatile private var done = false
  @volatile private var sink: AnyRef = _

  def main(args: Array[String]): Unit = {
    val liveMB = args.lift(0).map(_.toInt).getOrElse(64)
    val iterations = args.lift(1).map(_.toInt).getOrElse(2000000)
    val timeoutSeconds = args.lift(2).map(_.toInt).getOrElse(120)

    // Live object graph the collector has to mark on every collection, like
    // the heap of a test binary that has already run thousands of tests.
    val chunks = liveMB * 1024 * 1024 / (16 * 1024)
    live = Array.tabulate(chunks) { _ =>
      val chunk = new Array[AnyRef](1024)
      var i = 0
      while (i < chunk.length) { chunk(i) = new Array[Byte](0); i += 1 }
      chunk
    }

    def mutate(n: Int): Long = {
      var s = 0L
      var i = 0
      while (i < n) {
        val boxed = Integer.valueOf(1000 + (i & 1023))
        sink = boxed
        s += boxed.hashCode
        i += 1
      }
      s
    }

    val t0 = System.nanoTime()
    mutate(iterations)
    val aloneMs = (System.nanoTime() - t0) / 1000000
    println(s"liveMB=$liveMB iterations=$iterations, mutator alone: $aloneMs ms")

    val collections = new AtomicLong
    val progress = new AtomicLong
    val collector = new Thread(() =>
      while (!done) { System.gc(); collections.incrementAndGet() }
    )
    collector.setDaemon(true)
    val mutator = new Thread(() => {
      var left = iterations
      while (left > 0 && !done) {
        val step = Math.min(left, 1000)
        mutate(step)
        progress.addAndGet(step)
        left -= step
      }
    })
    mutator.setDaemon(true)
    val t1 = System.nanoTime()
    collector.start()
    mutator.start()
    var lastReport = 0L
    while (mutator.isAlive() &&
        (System.nanoTime() - t1) / 1000000000L < timeoutSeconds) {
      mutator.join(1000)
      val sec = (System.nanoTime() - t1) / 1000000000L
      if (sec >= lastReport + 10 && mutator.isAlive()) {
        lastReport = sec
        println(s"  ${sec}s: collections=${collections.get()} iterations=${progress.get()}")
      }
    }
    val elapsedMs = (System.nanoTime() - t1) / 1000000
    val finished = !mutator.isAlive()
    done = true
    val perCollection = progress.get() / Math.max(1L, collections.get())
    println(
      s"with collector loop: ${if (finished) "finished" else "TIMEOUT"} after $elapsedMs ms, " +
        s"collections=${collections.get()} iterations=${progress.get()} " +
        s"(~$perCollection iterations per collection, slowdown x${elapsedMs / Math.max(1L, aloneMs)})"
    )
    System.exit(if (finished) 0 else 1)
  }
}
