object Hello {
  def main(args: Array[String]): Unit = {
    val t = new Thread(() => println("Hello from thread"))
    t.start()
    t.join()
    try throw new Exception("BOOM")
    catch { case _: Exception => println("caught") }
  }
}
