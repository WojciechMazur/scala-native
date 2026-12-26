package scala.scalanative
package codegen

import scala.collection.mutable

private[codegen] class VirtualTable(cls: linker.Class)(implicit
    meta: Metadata
) {

  private val slots: mutable.UnrolledBuffer[nir.Sig] =
    cls.parent.fold {
      mutable.UnrolledBuffer.empty[nir.Sig]
    } { parent => meta.vtable(parent).slots.clone }
  private val impls: mutable.Map[nir.Sig, nir.Val] =
    mutable.Map.empty[nir.Sig, nir.Val]
  locally {
    def addSlot(sig: nir.Sig): Unit = {
      assert(!slots.contains(sig))
      val index = slots.size
      slots += sig
    }
    def addImpl(sig: nir.Sig): Unit = {
      val impl =
        cls
          .resolve(sig)
          .map(nir.Val.Global(_, nir.Type.Ptr))
          .getOrElse(nir.Val.Null)
      impls(sig) = impl
    }
    slots.foreach { sig => addImpl(sig) }
    val sigs =
      // Every method the class or its traits declare, so slots do not depend
      // on the calls made by the rest of the program
      if (meta.granular) meta.overridableMethods(cls)
      // Sorted: slot order must not follow hash order of calls
      else
        cls.calls.toSeq
          .filter(sig =>
            !impls.contains(sig) && meta.analysis.targets(cls, sig).size > 1
          )
          .sortBy(_.mangle)
    sigs.filterNot(impls.contains).foreach { sig =>
      addSlot(sig)
      addImpl(sig)
    }
  }
  val value: nir.Val =
    nir.Val.ArrayValue(nir.Type.Ptr, slots.map(impls).toSeq)
  val ty =
    value.ty
  def index(sig: nir.Sig): Int =
    slots.indexOf(sig)
  def at(index: Int): nir.Val =
    impls(slots(index))

}
