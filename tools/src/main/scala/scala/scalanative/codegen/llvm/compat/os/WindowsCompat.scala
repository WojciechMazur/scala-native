package scala.scalanative
package codegen.llvm
package compat.os

import scala.scalanative.codegen.llvm.AbstractCodeGen

private[codegen] class WindowsCompat(codegen: AbstractCodeGen)
    extends OsCompat(codegen) {

  final val ehWrapperName = "??_R0?AVExceptionWrapper@scalanative@@@8"
  final val ehWrapperTypeName = ".?AVExceptionWrapper@scalanative@@"

  // PROTOTYPE: landing pads with our own personality, see eh_windows.cpp
  private val usingLandingPads = {
    val config = codegen.meta.buildConfig.compilerConfig
    !config.is32BitPlatform &&
      !config.compileOptions.contains("-DSCALANATIVE_WINDOWS_CXX_EH")
  }

  private var personalityFn, typeidFor, ehWrapper: ir.GlobalId = _
  private var ehClass: ir.TypeId = _
  // The slot of the caught exception, in the entry block
  private var ehVar = ir.LocalId.None

  def personality: ir.Value = ir.Value.global(personalityFn)

  override def clearFunction(): Unit = ehVar = ir.LocalId.None

  override def genBlockAlloca(block: nir.ControlFlow.Block): Unit =
    if (!usingLandingPads && block.pred.isEmpty) {
      ehVar =
        functionBuilder.newLocal(types.ptr, moduleBuilder.names.name("eslot"))
      functionBuilder.alloca(types.ptr, ehVar, align = ir.Alignment(8))
    }

  override def genPrelude(): Unit =
    if (usingLandingPads)
      personalityFn =
        declare("scalanative_personality", types.i32, Nil, varargs = true)
    else genCxxPrelude()

  private def genCxxPrelude(): Unit = {
    val ptr = types.ptr
    def struct(name: String, fields: ir.TypeId*): ir.TypeId = {
      val t = types.named(name)
      types.setBody(t, ir.TypeIds(fields: _*), packed = false)
      moduleBuilder.placeType(t)
      t
    }
    typeidFor = declare("llvm.eh.typeid.for", types.i32, Seq(ptr))
    personalityFn =
      declare("__CxxFrameHandler3", types.i32, Nil, varargs = true)
    val typeDescriptor = struct(
      "rtti.TypeDescriptor34",
      ptr,
      ptr,
      types.array(ehWrapperTypeName.length + 1, types.i8)
    )
    val stdExceptionData = struct("struct.__std_exception_data", ptr, types.i8)
    val stdExceptionClass =
      struct("class.std::exception", ptr, stdExceptionData)
    ehClass =
      struct("class.scalanative::ExceptionWrapper", stdExceptionClass, ptr)
    val typeInfo =
      moduleBuilder.variable("??_7type_info@@6B@", ptr, isConstant = true)
    moduleBuilder.place(typeInfo)
    val comdat = moduleBuilder.comdat(ehWrapperName)
    moduleBuilder.placeComdat(comdat)
    val name = (ehWrapperTypeName + "\u0000").getBytes("UTF-8")
    ehWrapper = moduleBuilder.variable(
      ehWrapperName,
      isConstant = false,
      ir.Value.const(
        moduleBuilder.aggregate(
          typeDescriptor,
          ir.Values(
            ir.Value.global(typeInfo),
            ir.Value.const(moduleBuilder.constants.nullOf(ptr)),
            ir.Value.const(
              moduleBuilder.constants
                .data(types.array(name.length, types.i8), name)
            )
          )
        )
      ),
      ir.GlobalAttrs(linkage = ir.Linkage.LinkOnceODR, comdat = comdat)
    )
    moduleBuilder.place(ehWrapper)
  }

  // Cleanup landing pads need the Scala Native personality
  def supportsCleanupLandingPads: Boolean = false

  def genCleanupLandingPad(
      unwind: nir.Next.Unwind,
      pos: nir.SourcePosition,
      scopeId: nir.ScopeId
  ): Unit = util.unsupported("cleanup landing pads")

  def cleanupRethrow: ir.GlobalId = util.unsupported("cleanup landing pads")

  override def genLandingPad(
      unwind: nir.Next.Unwind,
      pos: nir.SourcePosition,
      scopeId: nir.ScopeId
  ): Unit =
    if (usingLandingPads) genScalaLandingPad(unwind)
    else genCxxCatchPad(unwind)

  /** The landing pad receives the exception itself, not an unwind header. */
  private def genScalaLandingPad(unwind: nir.Next.Unwind): Unit = {
    val nir.Next.Unwind(nir.Val.Local(excname, _), next) = unwind: @unchecked
    val rec = codegen.freshLocal(landingPadType)
    functionBuilder.startBlock(codegen.landingPadOf(excname))
    functionBuilder.landingPad(
      landingPadType,
      cleanup = false,
      ir.Values(ir.Value.const(moduleBuilder.constants.nullOf(types.ptr))),
      Array(false),
      rec
    )
    functionBuilder.extractValue(
      ir.Value.local(rec),
      Array(0),
      codegen.localOf(excname, types.ptr)
    )
    // The predecessor named by the phis of the handler
    val excsucc = codegen.landingPadSuccOf(excname)
    functionBuilder.br(excsucc)
    functionBuilder.startBlock(excsucc)
    functionBuilder.br(codegen.target(next))
  }

  private def genCxxCatchPad(unwind: nir.Next.Unwind): Unit = {
    val nir.Next.Unwind(nir.Val.Local(excname, _), next) = unwind
    val ptr = types.ptr
    val i32 = types.i32
    val excpad = codegen.landingPadOf(excname)
    val excsucc = codegen.landingPadSuccOf(excname)
    val exc = codegen.localOf(excname, ptr)
    val rec = codegen.freshLocal(types.token)
    val w1 = codegen.freshLocal(ptr)
    val w2 = codegen.freshLocal(ptr)
    val cpad = codegen.freshLocal(types.token)

    functionBuilder.startBlock(excpad)
    functionBuilder.catchSwitch(
      ir.Value.None,
      new ir.BlockIds(Array(excsucc.raw)),
      ir.BlockId.None,
      rec
    )

    functionBuilder.startBlock(excsucc)
    functionBuilder.catchPad(
      ir.Value.local(rec),
      ir.Values(
        ir.Value.global(ehWrapper),
        ir.Value.const(moduleBuilder.constants.int(i32, 8)),
        ir.Value.local(ehVar)
      ),
      cpad
    )
    functionBuilder.load(
      ptr,
      ir.Value.local(ehVar),
      w1,
      align = ir.Alignment(8)
    )
    functionBuilder.gep(
      ehClass,
      ir.Value.local(w1),
      ir.Values(
        ir.Value.const(moduleBuilder.constants.int(i32, 0)),
        ir.Value.const(moduleBuilder.constants.int(i32, 1))
      ),
      w2,
      flags = ir.InstFlags.Inbounds
    )
    functionBuilder.load(ptr, ir.Value.local(w2), exc, align = ir.Alignment(8))
    functionBuilder.catchRet(ir.Value.local(cpad), codegen.target(next))
  }
}
