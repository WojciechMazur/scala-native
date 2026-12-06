package scala.scalanative.runtime

import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

// Prototype probe: raw traces by the frame pointer walk and by libunwind
object Probe {
  @noinline def fp(): scala.Array[Long] = StackTrace.currentRawStackTrace()

  @noinline def unw(): scala.Array[Long] = {
    val context = stackalloc[Byte](unwind.sizeOfContext.toUSize)
    val cursor = stackalloc[Byte](unwind.sizeOfCursor.toUSize)
    val ip = stackalloc[CSize]()
    unwind.get_context(context)
    unwind.init_local(cursor, context)
    val b = scala.Array.newBuilder[Long]
    while (unwind.step(cursor) > 0) {
      if (unwind.get_reg(cursor, unwind.UNW_REG_IP, toRawPtr(ip)) == 0)
        b += (!ip).toLong
    }
    b.result()
  }

  def fpWalkAvailable: Boolean =
    StackTrace.framePointers.walk(toRawPtr(stackalloc[Ptr[Long]]())) >= 0

  def describe(addr: Long): String = {
    val e = StackTrace.materializeStackTrace(scala.Array(addr))
    if (e.isEmpty) f"0x$addr%x" else f"0x$addr%x ${e(0)}"
  }
}
