// Amplified variant of scripted platform-specific/shutdown ThreadsJoin:
// workers print and allocate continuously instead of sleeping up to a second.
object Test {
  def main(args: Array[String]): Unit = {
    val joinThreads = args.contains("--join")
    val sleepMillis = args.find(_.startsWith("--sleep=")).map(_.drop(8).toInt).getOrElse(1)
    // --spin-main: the main thread allocates too, so every thread is a mutator
    val spinMain = args.contains("--spin-main")
    def work(id: Int): Unit = {
      var i = 0
      while (true) {
        if (sleepMillis > 0) Thread.sleep(sleepMillis)
        i += 1
        if (i % 64 == 0) print(s"$id;")
        else new Array[Byte](256 + (i & 1023))
      }
    }
    val threads = List
      .tabulate(8) { id =>
        new Thread(() => {
          sys.addShutdownHook {
            // Keep the hook alive until runtime starts joining it
            Thread.sleep(50)
            println(s"On shutdown:$id")
          }
          work(id)
        })
      }
    threads.foreach(_.start())
    if (spinMain) work(9)
    if (joinThreads) threads.foreach(_.join())
  }
}
