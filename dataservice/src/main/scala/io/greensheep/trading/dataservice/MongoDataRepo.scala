package io.greensheep.trading.dataservice

import io.github.zeal18.zio.mongodb.bson.annotations.BsonId
import io.github.zeal18.zio.mongodb.driver.model.ReplaceOptions
import io.greensheep.trading.core.utils.TransientRetry
import io.github.zeal18.zio.mongodb.driver.indexes
import io.github.zeal18.zio.mongodb.driver.sorts.Sort
import io.github.zeal18.zio.mongodb.bson.BsonDocument
import io.github.zeal18.zio.mongodb.driver.{MongoClient, MongoDatabase, filters, updates}
import io.greensheep.trading.core.screens.{BreadthIndicators => MarketBreadth}
import io.greensheep.trading.core.types.{DailyQuoteData, IncomeStatements, MarketId, MarketIndex, Markets, Quote, ScreenStats, Stock, StockDescription, Watchlist}
import zio.*
import zio.stream.ZStream
import zio.interop.reactivestreams.*
import io.github.zeal18.zio.mongodb.bson.codecs.Codec.*
import io.github.zeal18.zio.mongodb.bson.codecs.{CaseClassCodec, Codec, Decoder, Encoder}
import org.bson.{BsonArray, BsonDocumentReader, BsonNull, BsonWriter}
import org.bson.codecs.{BsonDocumentCodec, EncoderContext}
import org.bson.codecs.configuration.CodecRegistries

import java.time.{Instant, LocalDate}
import io.greensheep.trading.core.types.AnnualFinancialData
import io.greensheep.trading.core.types.QuarterlyFinancialData
import io.greensheep.trading.core.types.StockFinancials





object MongoDataRepo {

  final case class StoredDailyQuotes(@BsonId ticker: String, quotes: Seq[Quote])

  final case class CachedIncomeStatements(@BsonId ticker: String, fetchedAt: Instant, statements: IncomeStatements)

  def getCachedIncomeStatements(ticker: String): ZIO[MongoDatabase, Throwable, Option[CachedIncomeStatements]] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      db.getCollection[CachedIncomeStatements]("income-statements").find(filters.eq("_id", ticker)).runHead
    }

  def cacheIncomeStatements(record: CachedIncomeStatements): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      db.getCollection[CachedIncomeStatements]("income-statements")
        .replaceOne(filters.eq("_id", record.ticker), record, ReplaceOptions(upsert = true))
        .unit
    }

  final case class StoredFinancials(
      @BsonId ticker: String,
      annual: Seq[AnnualFinancialData],
      quarterly: Seq[QuarterlyFinancialData]
  ) {
    def toDomain: StockFinancials = StockFinancials(ticker, annual, quarterly)
  }

  def mergeQuotes(existing: Seq[Quote], incoming: Seq[Quote]): Seq[Quote] = {
    val byDay = scala.collection.mutable.LinkedHashMap.empty[LocalDate, Quote]
    existing.sortBy(_.day.toEpochDay).foreach(quote => byDay.update(quote.day, quote))
    incoming.foreach(quote => byDay.update(quote.day, quote))
    byDay.values.toSeq.sortBy(_.day.toEpochDay)
  }

  def ensureIndexes: ZIO[MongoDatabase, Throwable, Unit] =
    for {
      db <- ZIO.service[MongoDatabase]
      watchlists = watchlistCollection(db)
      breadth = db.getCollection[MarketBreadth]("market-breadth")
      _ <- watchlists.createIndex(indexes.asc("screenName", "day")).retry(TransientRetry.mongo)
      _ <- breadth.createIndex(indexes.asc("date")).retry(TransientRetry.mongo)
    } yield ()




  implicit val screenStatsCodec: Codec[Map[String,String]] = Codec(
    (writer: BsonWriter, value: Map[String, String], encoderContext) => {
      writer.writeStartDocument()
      value.foreach { case (k, v) =>
        writer.writeString(k, v)
      }
      writer.writeEndDocument()
    },
    (reader, decoderContext) => {
      reader.readStartDocument()
      val map = scala.collection.mutable.Map[String, String]()
      while (reader.readBsonType() != org.bson.BsonType.END_OF_DOCUMENT) {
        val key = reader.readName()
        val value = reader.readString()
        map += (key -> value)
      }
      reader.readEndDocument()
      map.toMap
    }
  )

  private val watchlistCodec: Codec[Watchlist] = {
    val derived = Codec.derived[Watchlist]
    val documentCodec = new BsonDocumentCodec
    Codec[Watchlist](
      (writer, watchlist, context) => derived.encode(writer, watchlist, context),
      (reader, context) => {
        val document = documentCodec.decode(reader, context)
        // Old watchlist documents predate the generation timestamp.
        if (!document.containsKey("generatedAt")) document.put("generatedAt", BsonNull.VALUE)
        derived.decode(new BsonDocumentReader(document), context)
      }
    )
  }

  private def watchlistCollection(db: MongoDatabase) = {
    implicit val codec: Codec[Watchlist] = watchlistCodec
    db.getCollection[Watchlist]("watchlist")
  }

  private val stockUniverseCodec: Codec[StockUniverse] = {
    val derived = Codec.derived[StockUniverse]
    val documentCodec = new BsonDocumentCodec
    Codec[StockUniverse](
      (writer, universe, context) => derived.encode(writer, universe, context),
      (reader, context) => {
        val document = documentCodec.decode(reader, context)
        // Universes saved before issuer grouping have no issuer mapping.
        if (!document.containsKey("issuerByTicker")) document.put("issuerByTicker", BsonNull.VALUE)
        if (!document.containsKey("indexes")) document.put("indexes", new BsonArray())
        derived.decode(new BsonDocumentReader(document), context)
      }
    )
  }

  private def stockUniverseCollection(db: MongoDatabase) = {
    implicit val codec: Codec[StockUniverse] = stockUniverseCodec
    db.getCollection[StockUniverse]("stock-universe")
  }

  def build(url: String, dbName: String): ZLayer[Any, Throwable, MongoDataRepo] = ZLayer.succeed {
    val mongoLayer = MongoClient.live(url) >>> ZLayer.fromZIO(ZIO.serviceWith[MongoClient](_.getDatabase(dbName)))
    new MongoDataRepo() {
      override def saveStockUniverse(stockUniverse: StockUniverse): ZIO[Any, Throwable, Unit] =
        MongoDataRepo.saveStockUniverse(stockUniverse).provideLayer(mongoLayer)

      override def getStockUniverse: ZIO[Any, Throwable, StockUniverse] =
        MongoDataRepo.getStockUniverse.provideLayer(mongoLayer)

      override def updateDailyQuotes(ticker: String, quotes: Seq[Quote]): ZIO[Any, Throwable, Unit] =
        MongoDataRepo.updateDailyQuotes(ticker, quotes).provideLayer(mongoLayer)

      override def getPriceData(ticker: String): ZIO[Any, Throwable, DailyQuoteData] =
        MongoDataRepo.getPriceData(ticker).provideLayer(mongoLayer)

      override def hasStockUniverse: ZIO[Any, Throwable, Boolean] =
        MongoDataRepo.hasStockUniverse.provideLayer(mongoLayer)

      override def saveWatchlist(wl: Watchlist): ZIO[Any, Throwable, Unit] =
        MongoDataRepo.saveWatchlist(wl).provideLayer(mongoLayer)

      override def getWatchlistLatest(name: String): ZIO[Any, Throwable, Watchlist] =
        MongoDataRepo.getWatchlistLatest(name).provideLayer(mongoLayer)

      override def hasWatchlistsForDate(day: LocalDate): ZIO[Any, Throwable, Boolean] =
        MongoDataRepo.hasWatchlistsForDate(day).provideLayer(mongoLayer)

      override def getWatchlistsBetween(start: LocalDate, end: LocalDate): ZIO[Any, Throwable, Seq[Watchlist]] =
        MongoDataRepo.getWatchlistsBetween(start, end).provideLayer(mongoLayer)

      override def saveMarketBreadth(indicator: MarketBreadth): ZIO[Any, Throwable, Unit] =
        MongoDataRepo.saveMarketBreadth(indicator).provideLayer(mongoLayer)

      override def hasMarketBreadthForDate(day: LocalDate): ZIO[Any, Throwable, Boolean] =
        MongoDataRepo.hasMarketBreadthForDate(day).provideLayer(mongoLayer)

      override def getMarketBreadthBetween(start: LocalDate, end: LocalDate): ZIO[Any, Throwable, Seq[MarketBreadth]] =
        MongoDataRepo.getMarketBreadthBetween(start, end).provideLayer(mongoLayer)

      override def getMarketBreadthLatest(limit: Int): ZIO[Any, Throwable, Seq[MarketBreadth]] =
        MongoDataRepo.getMarketBreadthLatest(limit).provideLayer(mongoLayer)
    }
  }

  def saveStockUniverse(stockUniverse: StockUniverse): ZIO[MongoDatabase, Throwable, Unit] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = stockUniverseCollection(db)
      _ <- coll.replaceOne(filters.eq("_id", stockUniverse._id),
        stockUniverse,
        ReplaceOptions(upsert = true)).map(_.wasAcknowledged())

    } yield ()
  }

  def updateUniverseQuotes(symbols: Seq[String], day: LocalDate): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      stockUniverseCollection(db).updateOne(
        filters.eq("_id", "stock-universe"),
        updates.combine(updates.set("symbols", symbols), updates.max("lastUpdateQuotes", day))
      ).unit
    }

  def updateUniverseFinancialsDate(day: LocalDate): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      stockUniverseCollection(db)
        .updateOne(filters.eq("_id", "stock-universe"), updates.set("lastUpdateFinancials", day))
        .unit
    }

  def setUniverseIndexes(indexes: Seq[MarketIndex]): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      stockUniverseCollection(db)
        .updateOne(filters.eq("_id", "stock-universe"), updates.set("indexes", indexes))
        .unit
    }

  def updateFinancials(ticker: String, annual: Seq[AnnualFinancialData], quarterly: Seq[QuarterlyFinancialData]): ZIO[MongoDatabase, Throwable, Unit] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StoredFinancials]("financials")
      financials = StoredFinancials(ticker, annual, quarterly)
      _ <- coll
        .replaceOne(filters.eq("_id", ticker), financials, ReplaceOptions(upsert = true))
        .retry(TransientRetry.mongo)
        .map(_.wasAcknowledged())
    } yield ()
  }

  def hasFinancials(ticker: String): ZIO[MongoDatabase, Throwable, Boolean] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StoredFinancials]("financials")
      count <- coll.countDocuments(filters.eq("_id", ticker)).retry(TransientRetry.mongo).map(_.toInt)
    } yield count > 0
  }

  def presentFianancials(): ZIO[MongoDatabase, Throwable, Seq[StockFinancials]] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StoredFinancials]("financials")
      financials <- coll.find().runToSeq
    } yield financials.map(_.toDomain)
  }


  def getFinancials(ticker: String): ZIO[MongoDatabase, Throwable, StockFinancials] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StoredFinancials]("financials")
      financialsOpt <- coll.find(filters.eq("_id", ticker)).runHead.retry(TransientRetry.mongo)
      stored <- ZIO.fromOption(financialsOpt).orElseFail(new NoSuchElementException(s"No financials found for ticker $ticker"))
    } yield stored.toDomain
  }
  
  def ping: ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      db.listCollectionNames().runHead.unit.retry(TransientRetry.mongo)
    }

  def copyDatabase(source: MongoDatabase, dest: MongoDatabase): Task[Unit] =
    for {
      names <- source.listCollectionNames().runCollect
      _ <- ZIO.foreachDiscard(names) { name =>
        if (name.startsWith("system.") || name.contains('$')) ZIO.unit
        else copyCollection(source, dest, name)
      }
    } yield ()

  private def copyCollection(source: MongoDatabase, dest: MongoDatabase, name: String): Task[Unit] = {
    val src = source.getCollection[BsonDocument](name)
    val dst = dest.getCollection[BsonDocument](name)
    for {
      destCount <- dst.countDocuments()
      _ <- if (destCount > 0) {
        ZIO.logInfo(s"Skipping collection $name; destination already has $destCount documents")
      } else {
        src.find().run.toZIOStream().grouped(200).runForeach { chunk =>
          if (chunk.isEmpty) ZIO.unit
          else dst.insertMany(chunk.toSeq).unit
        } *> ZIO.logInfo(s"Copied collection $name")
      }
    } yield ()
  }

  def migrateLegacyUsIfNeeded(client: MongoClient): Task[Unit] = {
    val dest = client.getDatabase(MarketId.UsMassive.databaseName)
    val source = client.getDatabase(Markets.LegacyUsDatabaseName)
    for {
      destHas <- hasStockUniverse.provide(ZLayer.succeed(dest))
      _ <- if (destHas) {
        ZIO.logInfo(s"${MarketId.UsMassive.databaseName} already has stock-universe; skipping legacy copy")
      } else {
        for {
          sourceHas <- hasStockUniverse
            .provide(ZLayer.succeed(source))
            .catchAll { error =>
              ZIO.logInfo(s"Legacy database ${Markets.LegacyUsDatabaseName} not usable: ${error.getMessage}").as(false)
            }
          _ <- if (sourceHas) {
            ZIO.logInfo(
              s"Copying collections from ${Markets.LegacyUsDatabaseName} to ${MarketId.UsMassive.databaseName}"
            ) *> copyDatabase(source, dest)
          } else {
            ZIO.logInfo(s"No legacy ${Markets.LegacyUsDatabaseName} stock-universe to copy")
          }
        } yield ()
      }
    } yield ()
  }

  def hasStockUniverse: ZIO[MongoDatabase, Throwable, Boolean] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = stockUniverseCollection(db)
      count <- coll.countDocuments().map(_.toInt)
      _ <- ZIO.logInfo(s"Stock universe count: $count")
    } yield count > 0
  }

  def getStockUniverse: ZIO[MongoDatabase, Throwable, StockUniverse] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = stockUniverseCollection(db)
      su <- coll.find(filters.eq("_id", "stock-universe")).runHead
      universe <- ZIO.fromOption(su).orElseFail(new NoSuchElementException("No stock universe found"))
    } yield universe
  }

  def clearQuotes(ticker: String): ZIO[MongoDatabase, Throwable, Unit] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StoredDailyQuotes]("daily-quotes")
      _ <- coll.updateOne(filters.eq("_id", ticker), updates.set("quotes", Seq.empty)).map(_.wasAcknowledged())
    } yield ()
  }

  def updateDailyQuotes(ticker: String, quotes: Seq[Quote]): ZIO[MongoDatabase, Throwable, Unit] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StoredDailyQuotes]("daily-quotes")
      existing <- coll.find(filters.eq("_id", ticker)).runHead
      merged = mergeQuotes(existing.map(_.quotes).getOrElse(Seq.empty), quotes)
      _ <- coll
        .replaceOne(filters.eq("_id", ticker), StoredDailyQuotes(ticker, merged), ReplaceOptions(upsert = true))
        .retry(TransientRetry.mongo)
        .map(_.wasAcknowledged())
    } yield ()
  }

  def getPriceData(ticker: String): ZIO[MongoDatabase, Throwable, DailyQuoteData] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StoredDailyQuotes]("daily-quotes")
      stored <- coll.find(filters.eq("_id", ticker)).runHead
      data <- ZIO.fromOption(stored).orElseFail(new NoSuchElementException(s"No quotes found for ticker $ticker"))
    } yield DailyQuoteData(data.quotes)
  }

  def saveWatchlist(wl: Watchlist): ZIO[MongoDatabase, Throwable, Unit] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = watchlistCollection(db)
      _ <- coll.replaceOne(filters.eq("_id", wl.uuid),
        wl,
        ReplaceOptions(upsert = true)).map(_.wasAcknowledged())
    } yield ()
  }

  def latestQuoteDate: ZIO[MongoDatabase, Throwable, Option[LocalDate]] =
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StoredDailyQuotes]("daily-quotes")
      latest <- coll.find().sort(Sort.Desc("quotes.day")).limit(1).runHead
    } yield latest.flatMap(_.quotes.map(_.day).maxOption)

  def replaceDailyQuotes(ticker: String, quotes: Seq[Quote]): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      db.getCollection[StoredDailyQuotes]("daily-quotes")
        .replaceOne(filters.eq("_id", ticker), StoredDailyQuotes(ticker, mergeQuotes(Seq.empty, quotes)), ReplaceOptions(upsert = true))
        .retry(TransientRetry.mongo)
        .unit
    }

  def hasWatchlistsForDate(day: LocalDate): ZIO[MongoDatabase, Throwable, Boolean] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = watchlistCollection(db)
      count <- coll.countDocuments(filters.eq("day", day)).map(_.toInt)
    } yield count > 0
  }

  def getWatchlistsBetween(start: LocalDate, end: LocalDate): ZIO[MongoDatabase, Throwable, Seq[Watchlist]] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = watchlistCollection(db)
      publisher = coll
        .find(filters.and(
          filters.gte("day", start),
          filters.lte("day", end)
        ))
        .sort(Sort.Asc("day"))
      watchlists <- publisher.run.toZIOStream().runCollect.map(_.toSeq)
    } yield watchlists
  }

  def saveMarketBreadth(indicator: MarketBreadth): ZIO[MongoDatabase, Throwable, Unit] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[MarketBreadth]("market-breadth")
      _ <- coll
        .replaceOne(
          filters.eq("date", indicator.date),
          indicator,
          ReplaceOptions(upsert = true)
        )
        .map(_.wasAcknowledged())
    } yield ()
  }

  def hasMarketBreadthForDate(day: LocalDate): ZIO[MongoDatabase, Throwable, Boolean] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[MarketBreadth]("market-breadth")
      count <- coll.countDocuments(filters.eq("date", day)).map(_.toInt)
    } yield count > 0
  }

  def getMarketBreadthBetween(start: LocalDate, end: LocalDate): ZIO[MongoDatabase, Throwable, Seq[MarketBreadth]] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[MarketBreadth]("market-breadth")
      publisher = coll
        .find(filters.and(
          filters.gte("date", start),
          filters.lte("date", end)
        ))
        .sort(Sort.Asc("date"))
      breadth <- publisher.run.toZIOStream().runCollect.map(_.toSeq)
    } yield breadth
  }

  def getMarketBreadthLatest(limit: Int): ZIO[MongoDatabase, Throwable, Seq[MarketBreadth]] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[MarketBreadth]("market-breadth")
      publisher = coll
        .find()
        .sort(Sort.Desc("date"))
        .limit(limit)
      breadth <- publisher.run.toZIOStream().runCollect.map(_.toSeq.reverse)
    } yield breadth
  }

  def getWatchlistLatest(name: String, through: Option[LocalDate] = None): ZIO[MongoDatabase, Throwable, Watchlist] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = watchlistCollection(db)
      byName = filters.eq("screenName", name)
      query = through.fold(byName)(day => filters.and(byName, filters.lte("day", day)))
      watchlistOpt <- coll.find(query).sort(Sort.Desc("day")).runHead
      watchlist <- ZIO.fromOption(watchlistOpt).orElseFail(new NoSuchElementException(s"No watchlist found for name $name"))
    } yield watchlist
  }

  def getWatchlist(name: String, day: LocalDate) : ZIO[MongoDatabase, Throwable, Watchlist] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = watchlistCollection(db)
      watchlistOpt <- coll.find(filters.and(
        filters.eq("screenName", name),
        filters.eq("day", day)
      )).runHead
      watchlist <- ZIO.fromOption(watchlistOpt).orElseFail(new NoSuchElementException(s"No watchlist found for name $name and day $day"))
    } yield watchlist
  }

  def saveStockDescription(stock: StockDescription): ZIO[MongoDatabase, Throwable, StockDescription] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StockDescription]("stocks-description")
      _ <- coll.replaceOne(filters.eq("_id", stock.symbol),
        stock,
        ReplaceOptions(upsert = true)).map(_.wasAcknowledged())
    } yield stock
  }

  def getStockDescription(symbol: String): ZIO[MongoDatabase, Throwable, StockDescription] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StockDescription]("stocks-description")
      stockOpt <- coll.find(filters.eq("_id", symbol)).runHead
      stock <- ZIO.fromOption(stockOpt).orElseFail(new NoSuchElementException(s"No stock found for symbol $symbol"))
    } yield stock
  }

  /** Field updates prevent concurrent quote refreshes and narrative enrichment from erasing each other. */
  def updateStockListingMetadata(stock: StockDescription): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      db.getCollection[StockDescription]("stocks-description").updateOne(filters.eq("_id", stock.symbol),
        updates.combine(updates.set("companyName", stock.companyName), updates.set("primaryExchange", stock.primaryExchange))).unit
    }

  def updateStockNarrative(stock: StockDescription): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      db.getCollection[StockDescription]("stocks-description").updateOne(filters.eq("_id", stock.symbol),
        updates.combine(updates.set("description", stock.description), updates.set("sicCode", stock.sicCode),
          updates.set("sicDescription", stock.sicDescription))).unit
    }

  def getStockDescriptions(symbols: Seq[String]): ZIO[MongoDatabase, Throwable, Seq[StockDescription]] =
    if (symbols.isEmpty) ZIO.succeed(Seq.empty)
    else
      for {
        db <- ZIO.service[MongoDatabase]
        coll = db.getCollection[StockDescription]("stocks-description")
        pub = coll.find(filters.in("_id", symbols.distinct)).run
        stocks <- pub.toZIOStream().runCollect.map(_.toSeq)
      } yield stocks

  def getAllStockDescriptions: ZIO[MongoDatabase, Throwable, Seq[StockDescription]] = {
    for {
      db <- ZIO.service[MongoDatabase]
      coll = db.getCollection[StockDescription]("stocks-description")
      pub = coll.find().sort(Sort.Asc("_id")).run
      stocks <- pub.toZIOStream().runCollect.map(_.toSeq)
    } yield stocks
  }

}

trait MongoDataRepo {

  def saveStockUniverse(stockUniverse: StockUniverse): ZIO[Any, Throwable, Unit]

  def getStockUniverse: ZIO[Any, Throwable, StockUniverse]

  def hasStockUniverse: ZIO[Any, Throwable, Boolean]

  def updateDailyQuotes(ticker: String, quotes: Seq[Quote]): ZIO[Any, Throwable, Unit]

  def getPriceData(ticker: String): ZIO[Any, Throwable, DailyQuoteData]

  def saveWatchlist(wl: Watchlist): ZIO[Any, Throwable, Unit]

  def getWatchlistLatest(name: String): ZIO[Any, Throwable, Watchlist]

  def hasWatchlistsForDate(day: LocalDate): ZIO[Any, Throwable, Boolean]

  def getWatchlistsBetween(start: LocalDate, end: LocalDate): ZIO[Any, Throwable, Seq[Watchlist]]

  def saveMarketBreadth(indicator: MarketBreadth): ZIO[Any, Throwable, Unit]

  def hasMarketBreadthForDate(day: LocalDate): ZIO[Any, Throwable, Boolean]

  def getMarketBreadthBetween(start: LocalDate, end: LocalDate): ZIO[Any, Throwable, Seq[MarketBreadth]]

  def getMarketBreadthLatest(limit: Int): ZIO[Any, Throwable, Seq[MarketBreadth]]
}
