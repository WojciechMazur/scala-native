package scala.scalanative.runtime

import org.junit.Assert._
import org.junit.Test

import scala.scalanative.meta.LinktimeInfo.{
  isMultiShotContinuationsSupported, isMultithreadingEnabled
}

import Continuations.multi._

/** Multi-shot continuations, `Continuations.multi`. */
class MultiShotContinuationsTest extends ContinuationsApiTest:
  protected val api: Continuations.Api =
    if isMultiShotContinuationsSupported then Continuations.multi else null

  @Test def multiShotResumesManyTimes(): Unit =
    if isMultiShotContinuationsSupported then
      var resume: Int => Int = null
      val first = boundary[Int] {
        suspend[Int, Int] { k => resume = k; -1 } + 1
      }
      assertEquals(-1, first)
      assertEquals(2, resume(1))
      assertEquals(3, resume(2))

  @noinline private def suspendDeep(depth: Int, store: (Int => Int) => Unit)(
      using BoundaryLabel[Int]
  ): Int =
    if depth == 0 then suspend[Int, Int] { k => store(k); -1 }
    else suspendDeep(depth - 1, store) + 1

  private val depth = 5000

  private def deepContinuation(): Int => Int =
    var resume: Int => Int = null
    assertEquals(-1, boundary[Int](suspendDeep(depth, resume = _)))
    resume

  // Stacks of new threads and of `single` boundaries are committed on demand.
  @Test def resumesLargeContinuationsOnFreshStacks(): Unit =
    if isMultiShotContinuationsSupported && isMultithreadingEnabled then
      val resume = deepContinuation()
      @volatile var result = 0
      val thread = new Thread(() => result = resume(1))
      thread.start()
      thread.join()
      assertEquals(depth + 1, result)
      assertEquals(depth + 2, Continuations.single.boundary[Int](resume(2)))

  @Test def resumesLargeContinuationsOnSmallStacks(): Unit =
    if isMultiShotContinuationsSupported && isMultithreadingEnabled then
      val resume = deepContinuation()
      @volatile var result: Any = null
      val thread = new Thread(
        null,
        () =>
          result =
            try resume(1)
            catch case ex: StackOverflowError => ex,
        "small-stack",
        64 * 1024
      )
      thread.start()
      thread.join()
      result match
        case _: StackOverflowError => ()
        case value                 => assertEquals(depth + 1, value)

  @Test def cannotCaptureAcrossOneShotBoundary(): Unit =
    if isMultiShotContinuationsSupported then
      val result = boundary[Int] { label ?=>
        Continuations.single.boundary[Int] {
          assertThrows(
            classOf[IllegalStateException],
            () => suspend[Int, Int](_ => 1)(using label)
          )
          2
        }
      }
      assertEquals(2, result)

  @Test def oneShotCannotSuspendAcrossMultiShotBoundary(): Unit =
    if isMultiShotContinuationsSupported then
      val single = Continuations.single
      val result = single.boundary[Int] { label ?=>
        boundary[Int] {
          assertThrows(
            classOf[IllegalStateException],
            () => single.suspend[Int, Int](_ => 1)(using label)
          )
          2
        } + 1
      }
      assertEquals(3, result)

end MultiShotContinuationsTest
