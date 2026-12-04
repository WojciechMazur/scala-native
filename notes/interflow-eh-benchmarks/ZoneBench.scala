package ehbench

import java.util.concurrent.TimeUnit
import microbench.*
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

@Platforms(Array(Platform.Native), reason = "scala.scalanative.unsafe.Zone")
@State(Scope.Thread)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
class ZoneBench {
  @Param(Array("1024")) var size: Int = 0

  @Benchmark def zoneAcquire(): Long = {
    var sum = 0L
    var i = 0
    while (i < size) {
      sum += Zone.acquire { implicit z =>
        val p = alloc[Long](1)
        !p = i.toLong
        !p
      }
      i += 1
    }
    sum
  }
}
