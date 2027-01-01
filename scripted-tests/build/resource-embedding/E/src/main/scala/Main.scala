object Main {
  def main(args: Array[String]): Unit = {
    assert(
      getClass().getResourceAsStream("e-res") != null,
      "e-res should be embedded"
    )

    val is = getClass().getResourceAsStream("e-res")
    val data = Iterator.continually(is.read()).takeWhile(_ != -1).toList
    assert(
      data == List(0, 127, 255, 0, 128, 255),
      "the binary contents of e-res should be correct"
    )

    // Generated in build.sbt
    Seq(0, 1, 256, 5 << 20).foreach { size =>
      val is = getClass().getResourceAsStream(s"generated-$size")
      assert(is != null, s"generated-$size should be embedded")
      val bytes = is.readAllBytes()
      assert(bytes.length == size, s"${bytes.length} bytes instead of $size")
      var i = 0
      while (i < size) {
        assert(bytes(i) == (i * 31 >> 3).toByte, s"$size bytes differ at $i")
        i += 1
      }
    }
  }
}
