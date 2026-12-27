object Main {
  def main(args: Array[String]): Unit =
    assert((new Middle().twice + 1) == args(0).toInt, (new Middle().twice + 1))
}
