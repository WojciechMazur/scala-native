// Reproducer for ProcessTest.concurrentStartDoesNotLeakPipesToOtherChildren
// usage: <bin> <hello-script> [threads=8] [iterations=6] [rounds=1] [timeoutSeconds=60]
import java.io.{ByteArrayOutputStream, File, InputStream}
import java.nio.file.{Files, Paths}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReferenceArray}

object Test {
  private val isWindows =
    System.getProperty("os.name", "").toLowerCase.startsWith("windows")

  private def read(is: InputStream): String = {
    val out = new ByteArrayOutputStream()
    val buf = new Array[Byte](4096)
    var n = is.read(buf)
    while (n >= 0) { out.write(buf, 0, n); n = is.read(buf) }
    out.toString("UTF-8")
  }

  private def fds(pid: String): String = {
    val dir = new File(s"/proc/$pid/fd")
    val names = dir.list()
    if (names == null) "<no /proc fd dir>"
    else
      names
        .sortBy(n => scala.util.Try(n.toInt).getOrElse(-1))
        .map { n =>
          val target =
            try Files.readSymbolicLink(Paths.get(dir.getPath, n)).toString
            catch { case e: Throwable => "?" }
          s"$n->$target"
        }
        .mkString(" ")
  }

  private def cmdline(pid: Long): String =
    try
      new String(Files.readAllBytes(Paths.get(s"/proc/$pid/cmdline")), "UTF-8")
        .replace('\u0000', ' ')
        .trim
    catch { case e: Throwable => s"<gone: ${e.getClass.getSimpleName}>" }

  def main(args: Array[String]): Unit = {
    // Relative paths are looked up in the working directory and its parents.
    val script = {
      var dir = new File(".").getCanonicalFile()
      var found = new File(args(0))
      while (!found.isAbsolute() && dir != null && !new File(dir, args(0)).exists())
        dir = dir.getParentFile()
      if (!found.isAbsolute() && dir != null) found = new File(dir, args(0))
      found.getAbsolutePath()
    }
    println(s"script=$script exists=${new File(script).exists()}")
    val threads = args.lift(1).map(_.toInt).getOrElse(8)
    val iterations = args.lift(2).map(_.toInt).getOrElse(6)
    val rounds = args.lift(3).map(_.toInt).getOrElse(1)
    val timeoutSeconds = args.lift(4).map(_.toLong).getOrElse(60L)
    var failedRounds = 0
    var r = 0
    while (r < rounds) {
      if (!round(script, threads, iterations, timeoutSeconds, r))
        failedRounds += 1
      r += 1
    }
    println(s"RESULT rounds=$rounds failed=$failedRounds")
    System.exit(if (failedRounds == 0) 0 else 1)
  }

  private def round(
      script: String,
      threads: Int,
      iterations: Int,
      timeoutSeconds: Long,
      roundNo: Int
  ): Boolean = {
    val longLived = new ConcurrentLinkedQueue[Process]()
    val hellos = new ConcurrentLinkedQueue[Process]()
    val failures = new ConcurrentLinkedQueue[String]()
    val steps = new AtomicReferenceArray[String](threads)
    val startGate = new CountDownLatch(1)
    val finished = new CountDownLatch(threads)
    val cancelled = new AtomicBoolean(false)
    val mismatches = new AtomicInteger

    val workers = for (t <- 0 until threads) yield {
      val worker = new Thread(new Runnable {
        def run(): Unit = {
          try {
            startGate.await()
            var i = 0
            while (i < iterations && !cancelled.get()) {
              steps.set(t, s"i=$i start-cat")
              longLived.add(
                if (isWindows) new ProcessBuilder("findstr", "x").start()
                else new ProcessBuilder("/bin/cat").start()
              )
              steps.set(t, s"i=$i start-hello")
              val merged = (t + i) % 2 == 0
              val proc =
                (if (isWindows) new ProcessBuilder("cmd", "/c", script)
                 else new ProcessBuilder(script))
                  .redirectErrorStream(merged)
                  .start()
              hellos.add(proc)
              steps.set(t, s"i=$i close-stdin pid=${proc.pid()}")
              proc.getOutputStream().close()
              steps.set(t, s"i=$i read-stdout pid=${proc.pid()}")
              val out = read(proc.getInputStream())
              steps.set(t, s"i=$i waitFor pid=${proc.pid()}")
              val exited = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
              if (out.trim != "hello" || !exited) {
                mismatches.incrementAndGet()
                val err =
                  if (merged) "<merged>"
                  else
                    try read(proc.getErrorStream())
                    catch { case e: Throwable => s"<$e>" }
                failures.add(
                  s"t=$t i=$i pid=${proc.pid()} merged=$merged out=[${out.trim}] " +
                    s"exited=$exited exit=${if (exited) proc.exitValue().toString else "-"} " +
                    s"stderr=[${err.trim}]"
                )
              }
              i += 1
            }
            steps.set(t, "done")
          } catch {
            case e: Throwable =>
              failures.add(s"t=$t step=${steps.get(t)} threw $e")
              ()
          } finally finished.countDown()
        }
      })
      worker.setDaemon(true)
      worker.start()
      worker
    }

    startGate.countDown()
    val completed = finished.await(timeoutSeconds, TimeUnit.SECONDS)
    cancelled.set(true)

    if (!completed) {
      println(s"round $roundNo: TIMEOUT after ${timeoutSeconds}s, diagnostics:")
      var t = 0
      while (t < threads) { println(s"  worker $t: ${steps.get(t)}"); t += 1 }
      println(s"  self fds: ${fds("self")}")
      longLived.forEach { p =>
        if (p.isAlive())
          println(s"  cat pid=${p.pid()} cmd=[${cmdline(p.pid())}] fds: ${fds(p.pid().toString)}")
      }
      hellos.forEach { p =>
        if (p.isAlive())
          println(s"  hello pid=${p.pid()} cmd=[${cmdline(p.pid())}] fds: ${fds(p.pid().toString)}")
      }
    }

    var p = longLived.poll()
    val released = new java.util.ArrayList[Process]()
    while (p != null) {
      p.getOutputStream().close()
      released.add(p)
      p = longLived.poll()
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    released.forEach { p =>
      val left = Math.max(0L, deadline - System.nanoTime())
      if (!p.waitFor(left, TimeUnit.NANOSECONDS)) { p.destroyForcibly(); () }
    }
    finished.await(10, TimeUnit.SECONDS)
    hellos.forEach { p => if (p.isAlive()) { p.destroyForcibly(); () } }

    failures.forEach(f => println(s"round $roundNo: FAIL $f"))
    val ok = completed && failures.isEmpty()
    println(
      s"round $roundNo: ${if (ok) "ok" else "FAILED"} completed=$completed mismatches=${mismatches.get()}"
    )
    ok
  }
}
