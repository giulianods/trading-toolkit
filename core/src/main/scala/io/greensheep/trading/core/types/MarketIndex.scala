package io.greensheep.trading.core.types

import java.time.LocalDate
import java.util.Locale
import zio.json.*

final case class MarketIndex(symbol: String, name: String, currency: String, aliases: Seq[String] = Seq.empty) {
  def matches(query: String): Boolean = {
    def normalized(value: String) = value.trim.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")
    (Seq(symbol, name) ++ aliases).exists(value => normalized(value) == normalized(query))
  }
}
object MarketIndex {
  implicit val codec: JsonCodec[MarketIndex] = DeriveJsonCodec.gen[MarketIndex]

  def forCountry(country: String): Seq[MarketIndex] = country match {
    case "ro" => Seq(MarketIndex("BET", "Bucharest Exchange Trading", "RON"))
    case "us" => Seq(
      MarketIndex("SPX", "S&P 500", "USD", Seq("S&P", "GSPC")),
      MarketIndex("COMP", "Nasdaq Composite", "USD", Seq("Nasdaq", "IXIC")),
      MarketIndex("NDX", "Nasdaq-100", "USD", Seq("Nasdaq 100")),
      MarketIndex("RUT", "Russell 2000", "USD", Seq("Russell")),
      MarketIndex("DJI", "Dow Jones Industrial Average", "USD", Seq("Dow", "Dow Jones"))
    )
    case "de" => Seq(MarketIndex("DAX", "DAX Performance Index", "EUR"))
    case "jp" => Seq(MarketIndex("TOPIX", "Tokyo Stock Price Index", "JPY", Seq("TPX")))
    case "ca" => Seq(MarketIndex("TSX", "S&P/TSX Composite", "CAD", Seq("TSX Composite", "GSPTSE")))
    case _ => Seq.empty
  }
}

/** Daily index levels in points. Indices have no traded volume. */
final case class IndexBar(day: LocalDate, open: Double, high: Double, low: Double, close: Double) {
  def valid: Boolean =
    Seq(open, high, low, close).forall(p => p.isFinite && p > 0) &&
      low <= math.min(open, close) && high >= math.max(open, close)
}
object IndexBar { implicit val codec: JsonCodec[IndexBar] = DeriveJsonCodec.gen[IndexBar] }
