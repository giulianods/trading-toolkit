package io.greensheep.trading.core.types

import java.time.Instant
import zio.json.*

final case class IntradayBar(start: Instant, open: Double, high: Double, low: Double, close: Double, volume: Option[Long]) {
  def valid: Boolean =
    Seq(open, high, low, close).forall(price => price.isFinite && price > 0) &&
      low <= math.min(open, close) && high >= math.max(open, close) && volume.forall(_ >= 0)
}
object IntradayBar {
  implicit val codec: JsonCodec[IntradayBar] = DeriveJsonCodec.gen[IntradayBar]
}
