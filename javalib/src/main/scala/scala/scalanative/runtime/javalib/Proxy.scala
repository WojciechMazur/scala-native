package scala.scalanative
package runtime
package javalib

import scala.concurrent.duration.FiniteDuration

import scala.scalanative.annotation.alwaysinline
import scala.scalanative.runtime.Intrinsics

object Proxy {
  @alwaysinline
  def executeUncaughtExceptionHandler(
      handler: Thread.UncaughtExceptionHandler,
      thread: Thread,
      ex: java.lang.Throwable
  ): Unit = scala.scalanative.runtime.executeUncaughtExceptionHandler(
    handler = handler,
    thread = thread,
    throwable = ex
  )

  def GC_collect(): Unit = GC.collect()
  type GCWeakReferencesCollectedCallback = GC.WeakReferencesCollectedCallback
  def GC_setWeakReferencesCollectedCallback(
      callback: GCWeakReferencesCollectedCallback
  ): Unit = GC.setWeakReferencesCollectedCallback(callback)

  def reachabilityFence(ref: AnyRef): Unit = GC.reachabilityFence(ref)
  def GC_Boehm_weakRefInit(field: RawPtr): Unit = GC.Boehm.weakRefInit(field)
  def GC_Boehm_weakRefGet(field: RawPtr): AnyRef =
    Intrinsics.castRawPtrToObject(GC.Boehm.weakRefGet(field))
  def GC_Boehm_weakRefClear(field: RawPtr): Unit = GC.Boehm.weakRefClear(field)

  def GC_WeakSlots_register(slots: RawPtr, count: RawSize): Boolean =
    GC.WeakSlots.register(slots, count)
  def GC_WeakSlots_unregister(slots: RawPtr): Unit =
    GC.WeakSlots.unregister(slots)

  def imagesCount(): Int =
    Intrinsics.castRawSizeToInt(StaticRoots.imagesCount())

  /** String literals listed by a loaded image, null if it is not registered. */
  def stringListSection(image: Int): RawPtr = {
    val sections = StaticRoots.imageAt(Intrinsics.castIntToRawSize(image))
    if (Intrinsics.castRawPtrToLong(sections) == 0L) sections
    else {
      // The fifth {start, end} range of SNImageSections
      val ptrSize = Intrinsics.castRawSizeToInt(Intrinsics.sizeOf[RawPtr])
      Intrinsics.elemRawPtr(
        sections,
        Intrinsics.castIntToRawSize(8 * ptrSize)
      )
    }
  }

  def claimShutdownOnExit(): Unit = MainThreadShutdownContext.claimExit()
  def claimShutdownOnSignal(): Boolean = MainThreadShutdownContext.claimSignal()
  def shutdownHasStarted(): Boolean = MainThreadShutdownContext.hasStarted
  def isSignalShutdown(): Boolean = !MainThreadShutdownContext.gracefully

  def stealWork(maxSteals: Int): Unit =
    concurrent.NativeExecutionContext.queueInternal.stealWork(maxSteals)
  def stealWork(timeout: FiniteDuration): Unit =
    concurrent.NativeExecutionContext.queueInternal.stealWork(timeout)

  def stackTraceIterator(): Iterator[StackTraceElement] =
    StackTrace.stackTraceIterator()

  def defaultVirtualThreadScheduler: VirtualThreadScheduler =
    VirtualThread.defaultScheduler
}
