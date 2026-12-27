package scala.scalanative.build

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.ExecutionContext

import scala.scalanative.util.procs

/** Threads of the build. The optimizer recurses as deep as the call graph of
 *  the program, deeper than the default stack of a JVM thread allows.
 */
private[scalanative] object BuildThreads {
  final val StackSize = 32L * 1024 * 1024

  private val count = new AtomicInteger()

  def newThread(task: Runnable): Thread =
    new Thread(
      null,
      task,
      "scala-native-build-" + count.incrementAndGet(),
      StackSize
    )

  /** For callers without a context of their own, e.g. the tests */
  lazy val executionContext: ExecutionContext =
    ExecutionContext.fromExecutorService(newDaemonThreads(procs))

  /** Runs the compilers, which are other processes: as many threads as
   *  processors wait for them, so that the build goes on meanwhile.
   */
  lazy val compilers: ExecutionContext =
    ExecutionContext.fromExecutorService(newDaemonThreads(procs))

  /** Runs `body` with a context for tasks waiting for other tasks of the build,
   *  each in a thread of its own.
   */
  def withWaitingThreads[T](body: ExecutionContext => T): T = {
    val threads = Executors.newCachedThreadPool(newDaemonThread(_))
    try body(ExecutionContext.fromExecutorService(threads))
    finally threads.shutdown()
  }

  private def newDaemonThread(task: Runnable): Thread = {
    val thread = newThread(task)
    thread.setDaemon(true)
    thread
  }

  private def newDaemonThreads(count: Int) =
    Executors.newFixedThreadPool(count, newDaemonThread(_))

  object Implicits {
    implicit def global: ExecutionContext = executionContext
  }
}
