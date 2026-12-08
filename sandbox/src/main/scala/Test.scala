import scala.scalanative.unsafe._

@extern object AvRepro {
  def avrepro_install(): CInt = extern
  def avrepro_info(): Unit = extern
  def avrepro_probe(delta: CInt): CSSize = extern
  def avrepro_handled(): CInt = extern
}

object Test {
  def sweep(kind: String, run: Runnable => Unit): Unit = {
    var delta = 4096
    while (delta >= 0) {
      val d = delta
      var headroom = 0L
      System.out.print(s"$kind delta=$d ")
      System.out.flush()
      run(() => headroom = AvRepro.avrepro_probe(d).toLong)
      System.out.println(
        s"headroom=$headroom handled=${AvRepro.avrepro_handled()}"
      )
      System.out.flush()
      delta -= 16
    }
  }

  def main(args: Array[String]): Unit = {
    if (AvRepro.avrepro_install() == 0) {
      println("avrepro: not supported on this platform")
      return
    }
    AvRepro.avrepro_info()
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
    println("avrepro: done, no crash")
  }
}
