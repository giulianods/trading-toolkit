package io.greensheep.trading.service.services

import io.greensheep.trading.core.types.{IndexBar, IntradayBar}
import io.greensheep.trading.core.utils.{HttpStatusException, TransientRetry}
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.{Instant, LocalDate, ZoneId}
import zio.*
import zio.http.{Client, Header, Headers, QueryParams, Request, URL}
import zio.json.*

private[services] object YahooIndexFeed {
  private final case class Meta(symbol: String) derives JsonDecoder
  private final case class Prices(open: Seq[Option[Double]], high: Seq[Option[Double]],
      low: Seq[Option[Double]], close: Seq[Option[Double]]) derives JsonDecoder
  private final case class Indicators(quote: Seq[Prices]) derives JsonDecoder
  private final case class Series(meta: Meta, timestamp: Option[Seq[Long]], indicators: Indicators) derives JsonDecoder
  private final case class Chart(result: Option[Seq[Series]]) derives JsonDecoder
  private final case class Envelope(chart: Chart) derives JsonDecoder

  def decode(body: String, symbol: String, zone: ZoneId): Either[String, Seq[IndexBar]] =
    decodeBars(body, symbol).map(_.map(bar =>
      IndexBar(bar.start.atZone(zone).toLocalDate, bar.open, bar.high, bar.low, bar.close)))

  private def decodeBars(body: String, symbol: String): Either[String, Seq[IntradayBar]] =
    for {
      envelope <- body.fromJson[Envelope]
      series <- envelope.chart.result.flatMap(_.find(_.meta.symbol == symbol)).toRight(s"Yahoo Finance returned no series for $symbol")
    } yield series.indicators.quote.headOption.toSeq.flatMap { prices =>
      series.timestamp.toSeq.flatten.zipWithIndex.flatMap { case (timestamp, i) =>
        for {
          open <- prices.open.lift(i).flatten
          high <- prices.high.lift(i).flatten
          low <- prices.low.lift(i).flatten
          close <- prices.close.lift(i).flatten
        } yield IntradayBar(Instant.ofEpochSecond(timestamp), open, high, low, close, None)
      }
    }

  def history(symbol: String, from: LocalDate, to: LocalDate, zone: ZoneId): ZIO[Client, Throwable, Seq[IndexBar]] = {
    request(symbol, "1d", from.atStartOfDay(zone).toInstant, to.plusDays(1).atStartOfDay(zone).toInstant)
      .flatMap(body => ZIO.fromEither(decode(body, symbol, zone)).mapError(new IllegalStateException(_)))
  }

  def intraday(symbol: String, from: Instant, to: Instant): ZIO[Client, Throwable, Seq[IntradayBar]] =
    request(symbol, "5m", from, to)
      .flatMap(body => ZIO.fromEither(decodeBars(body, symbol)).mapError(new IllegalStateException(_)))

  private def request(symbol: String, interval: String, from: Instant, to: Instant): ZIO[Client, Throwable, String] = {
    val encoded = URLEncoder.encode(symbol, UTF_8)
    val endpoint = s"https://query1.finance.yahoo.com/v8/finance/chart/$encoded"
    val dates = QueryParams("interval" -> interval, "period1" -> from.getEpochSecond.toString,
      "period2" -> to.getEpochSecond.toString)
    ZIO.scoped {
      for {
        url <- ZIO.fromEither(URL.decode(endpoint))
        client <- ZIO.service[Client]
        request = Request.get(url.addQueryParams(dates)).copy(headers = Headers(
          Header.Custom("User-Agent", "trading-toolkit/1.0"), Header.Custom("Accept", "application/json")))
        response <- client.request(request)
        _ <- ZIO.fail(HttpStatusException(response.status.code, s"Yahoo Finance $symbol request failed")).when(!response.status.isSuccess)
        body <- response.body.asString
      } yield body
    }.retry(TransientRetry.http)
  }
}
