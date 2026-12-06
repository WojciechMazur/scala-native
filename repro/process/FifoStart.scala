// Reproducer: a start blocked on opening a FIFO redirect must not block the
// start of the process that opens the other end of the FIFO.
import java.io.{ByteArrayOutputStream, File}
import java.nio.file.Files

object Test {
  def main(args: Array[String]): Unit = {
    val fifo = Files.createTempDirectory("fifo-").resolve("fifo").toString
    assert(new ProcessBuilder("mkfifo", fifo).start().waitFor() == 0)
    @volatile var reader: Process = null
    @volatile var writer: Process = null
    val readerThread = new Thread(() =>
      reader = new ProcessBuilder("cat").redirectInput(new File(fifo)).start()
    )
    val writerThread = new Thread(() =>
      writer = new ProcessBuilder("/bin/sh", "-c", s"echo hello > '$fifo'").start()
    )
    readerThread.setDaemon(true)
    writerThread.setDaemon(true)
    readerThread.start()
    Thread.sleep(500) // the reader's start is now waiting for a writer
    writerThread.start()
    writerThread.join(10000)
    readerThread.join(10000)
    if (writerThread.isAlive() || readerThread.isAlive()) {
      println(s"DEADLOCK: writer started=${!writerThread.isAlive()} reader started=${!readerThread.isAlive()}")
      System.exit(1)
    }
    val out = new ByteArrayOutputStream()
    val buf = new Array[Byte](256)
    val is = reader.getInputStream()
    var n = is.read(buf)
    while (n >= 0) { out.write(buf, 0, n); n = is.read(buf) }
    println(s"ok: reader printed '${out.toString("UTF-8").trim}', exit codes ${reader.waitFor()} ${writer.waitFor()}")
  }
}
