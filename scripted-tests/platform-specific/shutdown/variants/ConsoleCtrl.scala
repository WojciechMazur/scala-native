import java.nio.file.{Files, Paths}
import java.util.concurrent.TimeUnit

import scala.scalanative.meta.LinktimeInfo.isWindows
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._
import scala.scalanative.windows.ConsoleApi._
import scala.scalanative.windows.ConsoleApiExt._
import scala.scalanative.windows.ErrorHandlingApi._
import scala.scalanative.windows.HandleApi._
import scala.scalanative.windows.ProcessThreadsApi._
import scala.scalanative.windows.ProcessThreadsApiExt._
import scala.scalanative.windows.ProcessThreadsApiOps._
import scala.scalanative.windows.SynchApi._
import scala.scalanative.windows.SynchApiExt._
import scala.scalanative.windows.WinUserApi._
import scala.scalanative.windows.WinUserApiExt._
import scala.scalanative.windows._

@extern object ConsoleDiag {
  def GetConsoleProcessList(list: Ptr[DWord], count: DWord): DWord = extern
  def GetConsoleCP(): UInt = extern
  @name("SetConsoleCtrlHandler")
  def rawSetHandler(handler: Ptr[Byte], add: CInt): CInt = extern
  @name("GenerateConsoleCtrlEvent")
  def rawGenerate(event: UInt, group: UInt): CInt = extern
}

object Probe {
  @volatile var hits = 0
  val handler: CFuncPtr1[DWord, Bool] = (event: DWord) => {
    if (event == 0.toUInt) hits += 1
    1
  }
  // Delivers CTRL_C_EVENT to this process' console, it must be alone in it
  def apply(label: String): Unit = {
    ConsoleDiag.rawSetHandler(CFuncPtr.toPtr(handler), 1)
    val before = hits
    val sent = ConsoleDiag.rawGenerate(0.toUInt, 0.toUInt)
    Thread.sleep(500)
    ConsoleDiag.rawSetHandler(CFuncPtr.toPtr(handler), 0)
    System.err.println(
      s"probe $label sent=$sent fired=${hits > before}"
    )
  }
}

object ConsoleCtrl {
  def consoleInfo(): String = {
    val list = stackalloc[DWord](16)
    val n = ConsoleDiag.GetConsoleProcessList(list, 16.toUInt).toInt
    val pids = (0 until n.min(16)).map(i => list(i).toInt).mkString(",")
    s"cp=${ConsoleDiag.GetConsoleCP()} window=${GetConsoleWindow() != null} procs=[$pids] self=${GetCurrentProcessId()}"
  }

  def main(args: Array[String]): Unit =
    if (!isWindows) println("skipped")
    else if (args(0) == "child") child(args(1), args(2), args(3))
    else {
      val failures = Seq("c", "break", "close").flatMap { mode =>
        try { parent(args(0), mode); None }
        catch { case e: Throwable => e.printStackTrace(); Some(mode) }
      }
      assert(failures.isEmpty, s"failed modes: $failures")
    }

  def child(mode: String, ready: String, started: String): Unit = {
    // Ignoring CTRL_C_EVENT is inherited from the process that started the
    // test (e.g. a JVM in a new process group), the parent may not reset it
    if (mode == "c") {
      Probe("child entry")
      SetConsoleCtrlHandler(null, add = false)
      Probe("child after windowslib reset")
      ConsoleDiag.rawSetHandler(null, 0)
      Probe("child after raw reset")
    }
    System.err.println(s"child $mode ${consoleInfo()}")
    Runtime.getRuntime.addShutdownHook(new Thread(() => {
      Files.createFile(Paths.get(started))
      println(s"hook start $mode")
      Thread.sleep(1000)
      println(s"hook done $mode")
    }))
    // Runs before the runtime handler
    assert(
      SetConsoleCtrlHandler(
        (event: DWord) => {
          scala.scalanative.libc.stdio.fprintf(
            scala.scalanative.libc.stdio.stderr,
            c"child got ctrl event %u\n",
            event
          )
          scala.scalanative.libc.stdio
            .fflush(scala.scalanative.libc.stdio.stderr)
          0
        },
        add = true
      ),
      "diag handler"
    )
    Files.createFile(Paths.get(ready))
    Thread.sleep(60000)
    println(s"not interrupted $mode")
  }

  def awaitFile(path: String, seconds: Int): Boolean = {
    val file = Paths.get(path)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    while (!Files.exists(file) && System.nanoTime() < deadline)
      Thread.sleep(20)
    Files.exists(file)
  }

  // The child may exit at any time once its hook has started
  def attached[T](pid: DWord, exited: => Boolean)(body: => T): Option[T] = {
    FreeConsole()
    if (!AttachConsole(pid)) {
      assert(exited, "AttachConsole")
      None
    } else
      try Some(body)
      finally FreeConsole()
  }

  def sendEvent(mode: String, pid: DWord, exited: => Boolean): Unit =
    mode match {
      case "close" =>
        // Detach first, CTRL_CLOSE_EVENT would also reach this process
        attached(pid, exited)(GetConsoleWindow()).foreach { window =>
          assert(window != null, "GetConsoleWindow")
          assert(
            PostMessageW(window, WM_CLOSE, 0.toUSize, 0.toSize) || exited,
            "PostMessageW"
          )
        }
      case _ =>
        attached(pid, exited) {
          System.err.println(s"attached $mode ${consoleInfo()}")
          SetConsoleCtrlHandler(null, add = true)
          // CTRL_C_EVENT reaches the whole console, here only the child
          val (event, group) =
            if (mode == "c") (CTRL_C_EVENT, 0.toUInt)
            else (CTRL_BREAK_EVENT, pid)
          assert(GenerateConsoleCtrlEvent(event, group), "GenerateConsoleCtrl")
        }
    }

  def parent(self: String, mode: String): Unit = Zone.acquire { implicit z =>
    val dir = Files.createTempDirectory("console-ctrl")
    val ready = dir.resolve("ready").toString
    val started = dir.resolve("started").toString
    def quote(s: String) = "\"" + s + "\""
    val cmd = Seq(quote(self), "child", mode, quote(ready), quote(started))
      .mkString(" ")
    val startup = alloc[StartupInfoW]()
    startup.cb = sizeOf[StartupInfoW].toUInt
    startup.flags = STARTF_USESTDHANDLES
    startup.stdInput = stdIn
    startup.stdOutput = stdOut
    startup.stdError = stdErr
    val flags = mode match {
      // A new process group ignores CTRL_C_EVENT
      case "c"     => CREATE_NO_WINDOW
      case "break" => CREATE_NO_WINDOW | CREATE_NEW_PROCESS_GROUP
      case "close" =>
        startup.flags = startup.flags | STARTF_USESHOWWINDOW
        startup.showWindow = 0.toUShort // SW_HIDE
        CREATE_NEW_CONSOLE
    }
    // The child inherits whether CTRL_C_EVENT is ignored
    if (mode == "c") Probe("parent start")
    if (!SetConsoleCtrlHandler(null, add = false))
      System.err.println(s"parent CTRL_C reset failed: ${GetLastError()}")
    if (mode == "c") {
      Probe("parent after windowslib reset")
      ConsoleDiag.rawSetHandler(null, 0)
      Probe("parent after raw reset")
      SetConsoleCtrlHandler(null, add = false)
    }
    System.err.println(s"parent $mode ${consoleInfo()}")
    val info = alloc[ProcessInformation]()
    assert(
      CreateProcessW(
        null,
        toCWideStringUTF16LE(cmd),
        null,
        null,
        true,
        flags,
        null,
        null,
        startup,
        info
      ),
      "CreateProcessW"
    )
    assert(awaitFile(ready, 60), "child not ready")
    def exited = WaitForSingleObject(info.process, 0.toUInt) == WAIT_OBJECT_0
    def signal() = sendEvent(mode, info.processId, exited)
    // A console event is occasionally not delivered, resend it
    val delivered = (1 to 10).exists { attempt =>
      // The hook may start just after a wait times out
      Files.exists(Paths.get(started)) || {
        if (attempt > 1) System.err.println(s"resending $mode")
        signal()
        awaitFile(started, 5)
      }
    }
    assert(delivered, s"hooks not started by $mode events")
    if (mode != "close") signal()
    assert(WaitForSingleObject(info.process, 60000.toUInt) == WAIT_OBJECT_0)
    val code = stackalloc[DWord]()
    assert(GetExitCodeProcess(info.process, code))
    println(s"exit $mode ${(!code).toInt}")
    CloseHandle(info.process)
    CloseHandle(info.thread)
  }
}
