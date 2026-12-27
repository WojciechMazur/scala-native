object Main {
  def main(args: Array[String]): Unit = {
    val core: Core = new Middle()
    assert(core.added == args(0).toInt, core.added)
  }
}
