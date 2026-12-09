package io.greensheep.trading.service.services

import io.github.zeal18.zio.mongodb.driver.MongoDatabase
import io.greensheep.providers.bvb.BvbClient
import io.greensheep.providers.eodhd.EodhdClient
import io.greensheep.providers.jquants.{JquantsClient, JquantsSettings}
import io.greensheep.trading.core.types.{IndexBar, MarketDefinition, MarketIndex}
import io.greensheep.trading.core.utils.LocalConfig
import io.greensheep.trading.dataservice.{BvbBridge, IndexRepo, MongoDataRepo}
import java.time.{LocalDate, ZoneId}
import zio.*
import zio.json.*

object IndexServices {
  final case class History(index: MarketIndex, source: Option[String], sourceSymbol: Option[String], bars: Seq[IndexBar])
  object History { implicit val codec: JsonCodec[History] = DeriveJsonCodec.gen[History] }

  def catalog(country: String): ZIO[MongoDatabase, Throwable, Seq[MarketIndex]] =
    MongoDataRepo.getStockUniverse.map(_.indexes).catchSome { case _: NoSuchElementException => ZIO.succeed(Seq.empty) }
      .map(indexes => if (indexes.nonEmpty) indexes else MarketIndex.forCountry(country))

  def history(country: String, query: String): ZIO[MongoDatabase, Throwable, History] = for {
    _ <- ZIO.fail(new IllegalArgumentException("name must contain 1–100 characters"))
      .when(query.trim.isEmpty || query.length > 100)
    indexes <- catalog(country)
    index <- ZIO.fromOption(indexes.find(_.matches(query))).orElseFail(new NoSuchElementException(s"Unknown index: $query"))
    stored <- IndexRepo.read(index.symbol)
  } yield History(index, stored.map(_.source), stored.map(_.sourceSymbol), stored.fold(Seq.empty[IndexBar])(_.bars))

  private val eodhdSymbols = Map("SPX" -> "GSPC", "COMP" -> "IXIC", "TSX" -> "GSPTSE", "DAX" -> "GDAXI")

  private[services] def yahooSymbol(symbol: String): String = s"^${eodhdSymbols.getOrElse(symbol, symbol)}"

  private[services] def source(country: String, index: MarketIndex, hasEodhd: Boolean): (String, String) = country match {
    case "ro" => "bvb" -> index.symbol
    case "jp" => "jquants" -> index.symbol
    case "us" | "de" if !hasEodhd => "yahoo" -> yahooSymbol(index.symbol)
    case _ => "eodhd" -> s"${eodhdSymbols.getOrElse(index.symbol, index.symbol)}.INDX"
  }

  def refresh(market: MarketDefinition): ZIO[MarketDataServices.Environment & MongoDatabase, Throwable, Unit] = for {
    indexes <- catalog(market.id.country)
    now <- Clock.instant
    zone = ZoneId.of(market.timeZone)
    end = if (market.id.country == "us") AlpacaClient.latestSessionCandidate(now)
      else now.atZone(zone).toLocalDate.minusDays(if (market.id.country == "jp") 1 + JquantsSettings.DataDelayDays else 1)
    hasEodhd <- ZIO.succeed(LocalConfig.get("eodhd.api.key").isDefined)
    outcomes <- ZIO.foreach(indexes) { index =>
      val (provider, ticker) = source(market.id.country, index, hasEodhd)
      sync(index, provider, ticker, end) { (from, to) => provider match {
        case "bvb" => ZIO.serviceWithZIO[BvbClient](_.history(ticker, from, to, adjusted = false)).map(_.map { bar =>
          val quote = BvbBridge.barToQuote(bar)
          IndexBar(quote.day, quote.o, quote.h, quote.l, quote.c)
        })
        case "jquants" => ZIO.serviceWithZIO[JquantsClient](_.topixHistory(from, to))
        case "yahoo" => YahooIndexFeed.history(ticker, from, to, zone)
        case _ => ZIO.serviceWithZIO[EodhdClient](_.indexHistory(ticker, from, to))
      }}.tapError(error => ZIO.logWarning(s"${market.id.id} index ${index.symbol} ($provider $ticker): ${error.getMessage}"))
        .either.map(index.symbol -> _)
    }
    failed = outcomes.collect { case (symbol, Left(_)) => symbol }
    _ <- ZIO.fail(new IllegalStateException(s"Index history refresh failed for ${failed.mkString(", ")}")).when(failed.nonEmpty)
  } yield ()

  private[services] def sync[R](index: MarketIndex, provider: String, ticker: String, end: LocalDate)(
      fetch: (LocalDate, LocalDate) => ZIO[R, Throwable, Seq[IndexBar]]
  ): ZIO[R & MongoDatabase, Throwable, Unit] = for {
    stored <- IndexRepo.read(index.symbol)
    previous = stored.filter(h => h.source == provider && h.sourceSymbol == ticker).toSeq.flatMap(_.bars)
    start = previous.lastOption.fold(end.minusMonths(QuotesServices.DefaultHistoryMonths))(_.day.minusDays(7))
    incoming <- if (end.isBefore(start)) ZIO.succeed(Seq.empty[IndexBar]) else fetch(start, end)
    valid = incoming.filter(b => b.valid && !b.day.isBefore(start) && !b.day.isAfter(end))
    _ <- ZIO.fail(new IllegalStateException("Provider returned no valid index bars for initialization"))
      .when(previous.isEmpty && valid.isEmpty)
    merged = (previous ++ valid).map(bar => bar.day -> bar).toMap.values.toVector.sortBy(_.day)
    _ <- IndexRepo.save(IndexRepo.History(index.symbol, provider, ticker, merged)).when(valid.nonEmpty && merged != previous)
  } yield ()
}
