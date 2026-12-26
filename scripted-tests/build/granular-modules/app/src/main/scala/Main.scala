object Main {
  def main(args: Array[String]): Unit =
    assert(new Middle().twice == args(0).toInt, new Middle().twice)
}
