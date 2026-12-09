import scala.scalanative.unsafe._

@extern object AvRepro {
  def avrepro_install(): CInt = extern
  def avrepro_info(): Unit = extern
  def avrepro_probe(delta: CInt): CSSize = extern
  def avrepro_handled(): CInt = extern
  def avrepro_wild_read(): CInt = extern
  def avrepro_frame(): CSSize = extern
  def avrepro_frame_flags(): CInt = extern
  def avrepro_grow(bytes: CInt): CSSize = extern
}

object Test {
  def sweep(kind: String, run: Runnable => Unit, grow: Int = 0): Unit = {
    var delta = 20480
    while (delta >= 0) {
      val d = delta
      var headroom = 0L
      var committed = 0L
      System.out.print(s"$kind delta=$d ")
      System.out.flush()
      run { () =>
        if (grow > 0) committed = AvRepro.avrepro_grow(grow).toLong
        headroom = AvRepro.avrepro_probe(d).toLong
      }
      System.out.println(
        s"headroom=$headroom handled=${AvRepro.avrepro_handled()} " +
          s"frame=${AvRepro.avrepro_frame()} " +
          s"flags=0x${AvRepro.avrepro_frame_flags().toHexString} " +
          s"committed=$committed"
      )
      System.out.flush()
      delta -= (if (delta > 4096) 512 else 64)
    }
  }

  def main(args: Array[String]): Unit = {
    // Controls: an unhandled wild read, on a platform or a virtual thread
    args.headOption match {
      case None =>
        println("Hello, World!")
        return
      case Some("crash-platform") =>
        val t = new Thread(() => { AvRepro.avrepro_wild_read(); () })
        t.start(); t.join()
        return
      case Some("crash-virtual") =>
        Thread
          .ofVirtual()
          .start(() => { AvRepro.avrepro_wild_read(); () })
          .join()
        return
      case _ => ()
    }
    if (AvRepro.avrepro_install() == 0) {
      println("avrepro: not supported on this platform")
      return
    }
    AvRepro.avrepro_info()
    if (args.headOption.contains("info")) return
    val mode = args.headOption.getOrElse("all")
    if (mode == "all" || mode == "platform")
      sweep(
        "platform",
        r => { val t = new Thread(r); t.start(); t.join() }
      )
    if (mode == "all" || mode == "virtual")
      sweep(
        "virtual",
        r => Thread.ofVirtual().start(r).join()
      )
    if (mode == "all" || mode == "virtual-grown")
      sweep(
        "virtual-grown",
        r => Thread.ofVirtual().start(r).join(),
        grow = 64 * 1024
      )
    println("avrepro: done, no crash")
  }
}
