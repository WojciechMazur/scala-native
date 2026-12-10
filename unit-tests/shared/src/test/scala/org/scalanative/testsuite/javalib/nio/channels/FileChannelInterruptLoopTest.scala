package org.scalanative.testsuite.javalib.nio.channels

import org.junit.Assert._
import org.junit.Test

// Temporary (#5666): repeats one test in-process to catch a rare failure.
class FileChannelInterruptLoopTest {
  @Test def loopCloseWakesChannelReadWaitingForStreamRead(): Unit = {
    val iterations = sys.env.getOrElse("DIAG_ITERATIONS", "3").toInt
    val test = new FileChannelInterruptTest
    var failures = 0
    for (i <- 1 to iterations) {
      val start = System.nanoTime()
      try test.closeWakesChannelReadWaitingForStreamRead()
      catch {
        case e: Throwable =>
          failures += 1
          System.err.println(s"DIAG iteration $i failed: $e")
      }
      val ms = (System.nanoTime() - start) / 1000000L
      if (ms > 3000L) System.err.println(s"DIAG iteration $i took $ms ms")
    }
    System.err.println(s"DIAG failures: $failures / $iterations")
    assertEquals("failed iterations", 0, failures)
  }
}
