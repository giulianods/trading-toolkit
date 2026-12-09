package io.greensheep.trading.service.services

import io.github.zeal18.zio.mongodb.driver.MongoDatabase
import io.greensheep.providers.bvb.BvbClient
import io.greensheep.trading.core.types.{IntradayBar, MarketDefinition}
import io.greensheep.trading.core.utils.LocalConfig
import io.greensheep.trading.dataservice.{IntradayRepo, MongoDataRepo}
import java.time.{DayOfWeek, Instant, LocalDate, LocalTime, ZoneId}
import java.util.Locale
import zio.*
import zio.http.Client
import zio.json.*

object IntradayServices {
  private val IntervalSeconds = 300L
  private val Stock = "stock"
  private val Index = "index"

  final case class History(symbol: String, source: String, intervalMinutes: Int, bars: Seq[IntradayBar])
  object History { implicit val encoder: JsonEncoder[History] = DeriveJsonEncoder.gen[History] }

  def stockSource(market: MarketDefinition): Option[String] = market.id.country match {
    case "ro" if market.sources.prices == "bvb" => Some("bvb")
    case "us" if market.sources.prices == "alpaca" ||
        Seq("alpaca.api.key", "alpaca.api.secret").forall(key => LocalConfig.get(key).exists(_.nonEmpty)) => Some("alpaca-sip")
    case _ => None
  }

  private def indexSource(market: MarketDefinition): Option[String] = market.id.country match {
    case "ro" => Some("bvb")
    case "us" => Some("yahoo")
    case _ => None
  }

  def supported(market: MarketDefinition): Boolean = stockSource(market).isDefined || indexSource(market).isDefined

  def history(market: MarketDefinition, query: String, index: Boolean, days: Int): ZIO[MongoDatabase, Throwable, History] =
    for {
      source <- ZIO.fromOption(if (index) indexSource(market) else stockSource(market))
        .orElseFail(new NoSuchElementException(s"Intraday data unavailable for ${market.id.id}"))
      _ <- ZIO.fail(new IllegalArgumentException("The ticker or index name must contain 1–100 characters"))
        .when(query.trim.isEmpty || query.length > 100)
      symbol <- if (index) IndexServices.catalog(market.id.country).flatMap(indexes =>
        ZIO.fromOption(indexes.find(_.matches(query)).map(_.symbol))
          .orElseFail(new NoSuchElementException(s"Unknown index: $query")))
        else ZIO.succeed(query.trim.toUpperCase(Locale.ROOT))
      now <- Clock.instant
      day = now.atZone(ZoneId.of(market.timeZone)).toLocalDate
      bars <- IntradayRepo.read(if (index) Index else Stock, symbol, day.minusDays(days - 1L), day)
    } yield History(symbol, source, 5, bars)

  def collector(market: MarketDefinition): UIO[ZIO[MongoDatabase & Client & BvbClient, Throwable, Unit]] =
    (for {
      cursors <- Ref.make(Map.empty[String, Instant])
      finalized <- Ref.make(Option.empty[LocalDate])
    } yield {
      for {
        now <- Clock.instant
        zone = ZoneId.of(market.timeZone)
        local = now.atZone(zone)
        day = local.toLocalDate
        finalizedDay <- finalized.get
        isRomania = market.id.country == "ro"
        open = LocalTime.of(if (isRomania) 7 else 4, 0)
        finalRefresh = LocalTime.of(if (isRomania) 19 else 20, 30)
        tradingDay = local.getDayOfWeek.getValue <= DayOfWeek.FRIDAY.getValue
        _ <- IntradayRepo.purgeBefore(day.minusDays(IntradayRepo.RetentionDays - 1L))
        _ <- (poll(market, cursors, now, zone, day) *>
          finalized.set(Some(day)).unless(local.toLocalTime.isBefore(finalRefresh))).when(
          tradingDay && !local.toLocalTime.isBefore(open) && !finalizedDay.contains(day)
        )
      } yield ()
    })

  private def poll(market: MarketDefinition, cursors: Ref[Map[String, Instant]], now: Instant, zone: ZoneId, day: LocalDate)
      : ZIO[MongoDatabase & Client & BvbClient, Throwable, Unit] = {
    val start = day.atStartOfDay(zone).toInstant
    val delayed = now.minusSeconds(15 * 60L)
    val stockEnd = closedThrough(delayed)
    val indexEnd = closedThrough(now)

    def store(kind: String, symbol: String, through: Instant, bars: Seq[IntradayBar]) =
      IntradayRepo.upsert(kind, symbol, day, bars.filter(bar =>
        bar.valid && !bar.start.isBefore(start) && bar.start.isBefore(through)))

    def bvb(kind: String, symbol: String, through: Instant) =
      ZIO.serviceWithZIO[BvbClient](_.intraday(symbol, start, through, adjusted = kind == Stock)).flatMap { bars =>
        store(kind, symbol, through, bars.map(bar =>
          IntradayBar(Instant.ofEpochSecond(bar.time), bar.open, bar.high, bar.low, bar.close,
            Option.when(kind == Stock)(bar.volume))))
      }

    val stocks = ZIO.foreachDiscard(stockSource(market)) { source =>
      for {
        universe <- MongoDataRepo.getStockUniverse
        symbols = universe.symbols.distinct.sorted
        _ <- ZIO.fail(new IllegalStateException("Stock universe is empty")).when(symbols.isEmpty)
        _ <- if (source == "bvb") attemptEach(symbols)(symbol => bvb(Stock, symbol, stockEnd))
        else
          attemptEach(symbols.grouped(AlpacaClient.batchSize).toVector) { batch =>
            for {
              completed <- cursors.get
              earliest = batch.map(symbol => completed.get(symbol).filter(_.isAfter(start)).getOrElse(start)).min
              overlap = earliest.minusSeconds(3 * IntervalSeconds)
              from = if (overlap.isBefore(start)) start else overlap
              result <- AlpacaClient.intraday(batch, from, stockEnd.minusSeconds(1))
              _ <- ZIO.foreachParDiscard(result) { case (symbol, bars) =>
                store(Stock, symbol, stockEnd, bars.map(bar => IntradayBar(bar.t, bar.o, bar.h, bar.l, bar.c, Some(bar.v))))
              }.withParallelism(12)
              _ <- cursors.update(_ ++ batch.map(_ -> stockEnd))
            } yield ()
          }
      } yield ()
    }

    val indices = IndexServices.catalog(market.id.country).flatMap { indexes =>
      attemptEach(indexes.map(_.symbol)) { symbol =>
        indexSource(market) match {
          case Some("bvb") => bvb(Index, symbol, indexEnd)
          case Some("yahoo") =>
            val ticker = IndexServices.yahooSymbol(symbol)
            val firstClosedBar = day.atTime(9, 35).atZone(zone).toInstant
            YahooIndexFeed.intraday(ticker, start, indexEnd).flatMap(store(Index, symbol, indexEnd, _))
              .unless(indexEnd.isBefore(firstClosedBar)).unit
          case _ => ZIO.unit
        }
      }
    }

    indices.either.zipWith(stocks.either)((_, _)).flatMap { case (indexResult, stockResult) =>
      val errors = Seq(indexResult, stockResult).collect { case Left(error) => error.getMessage }
      ZIO.fail(new IllegalStateException(errors.mkString(". "))).when(errors.nonEmpty).unit
    }
  }

  private def closedThrough(now: Instant): Instant =
    Instant.ofEpochSecond(Math.floorDiv(now.getEpochSecond, IntervalSeconds) * IntervalSeconds)

  private def attemptEach[R, A](items: Seq[A])(fetch: A => ZIO[R, Throwable, Unit]): ZIO[R, Throwable, Unit] =
    ZIO.foreach(items)(item => fetch(item).tapError(error =>
      ZIO.logWarning(s"Intraday refresh for $item failed: ${error.getMessage}")).either).flatMap { outcomes =>
      val failures = outcomes.count(_.isLeft)
      ZIO.fail(new IllegalStateException(s"$failures of ${items.size} intraday requests or writes failed"))
        .when(failures > 0).unit
    }
}
