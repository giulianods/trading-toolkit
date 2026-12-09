package io.greensheep.providers.bvb

import java.time.{Instant, LocalDate}
import java.time.ZoneId

object BvbHistoryRequest {

  val ResolutionDaily: String = "1D"
  val CurrencyRon: String = "RON"

  def countback(from: LocalDate, to: LocalDate): Int = {
    val days = java.time.temporal.ChronoUnit.DAYS.between(from, to).toInt + 5
    math.max(1, math.min(BvbSettings.HistoryCountbackCap, days))
  }

  def unixSeconds(day: LocalDate, zone: ZoneId = ZoneId.of("Europe/Bucharest")): Long =
    day.atStartOfDay(zone).toEpochSecond

  def buildUrl(
      symbol: String,
      from: LocalDate,
      to: LocalDate,
      baseUrl: String = BvbSettings.DatafeedBaseUrl,
      adjusted: Boolean = true,
      currencyCode: String = CurrencyRon
  ): String = {
    historyUrl(symbol, unixSeconds(from), unixSeconds(to.plusDays(1)), ResolutionDaily,
      countback(from, to), adjusted, baseUrl, currencyCode)
  }

  def intradayUrl(symbol: String, from: Instant, to: Instant, adjusted: Boolean): String =
    historyUrl(symbol, from.getEpochSecond, to.getEpochSecond, "5", 500, adjusted, BvbSettings.DatafeedBaseUrl, CurrencyRon)

  private def historyUrl(symbol: String, from: Long, to: Long, resolution: String,
      count: Int, adjusted: Boolean, baseUrl: String, currencyCode: String): String = {
    val encoded = java.net.URLEncoder.encode(symbol, "UTF-8")
    val adjust = if (adjusted) 1 else 0
    s"$baseUrl/api/history?symbol=$encoded&from=$from&to=$to&rs=$resolution&ajust=$adjust&countback=$count&currencyCode=$currencyCode"
  }

  def symbolInfoUrl(symbol: String, baseUrl: String = BvbSettings.DatafeedBaseUrl): String =
    s"$baseUrl/api/symbols?symbol=${java.net.URLEncoder.encode(symbol, "UTF-8")}"
}
