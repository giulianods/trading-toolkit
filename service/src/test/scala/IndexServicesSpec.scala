package io.greensheep.trading.service.services

import io.github.zeal18.zio.mongodb.driver.{MongoClient, MongoDatabase}
import io.greensheep.trading.core.types.{IndexBar, MarketId, MarketIndex, Markets, Quote}
import io.greensheep.trading.dataservice.{IndexRepo, MarketStore, MongoDataRepo, StockUniverse}
import io.greensheep.trading.service.app.AppHealth
import java.time.{LocalDate, ZoneId}
import java.util.UUID
import zio.*
import zio.http.*
import zio.json.*
import zio.test.*

object IndexServicesSpec extends ZIOSpecDefault {
  private val end = LocalDate.parse("2026-11-25")
  private def bar(day: LocalDate, value: Double) = IndexBar(day, value, value + 1, value - 1, value)
  private def read[A: JsonDecoder](response: Response): Task[A] = response.body.asString.flatMap(body =>
    ZIO.fromEither(body.fromJson[A]).mapError(error => new IllegalStateException(s"${response.status}: $error")))

  def spec = suite("Market index data")(
    test("each market has benchmark metadata and US name lookup distinguishes the two Nasdaq indexes") {
      val us = MarketIndex.forCountry("us")
      val ru = us.find(_.matches(" russell ")).get
      assertTrue(Markets.catalog.keys.forall(id => MarketIndex.forCountry(id.country).nonEmpty),
        us.find(_.matches("S&P  500")).exists(_.symbol == "SPX"),
        us.find(_.matches("NASDAQ")).exists(_.symbol == "COMP"),
        us.find(_.matches("nasdaq 100")).exists(_.symbol == "NDX"),
        IndexServices.source("us", ru, hasEodhd = true) == ("eodhd", "RUT.INDX"),
        IndexServices.source("us", us.head, hasEodhd = false) == ("yahoo", "^GSPC"))
    },
    test("decodes the named Yahoo series in the market zone and leaves out rows with missing values") {
      val body = """{"chart":{"result":[{"meta":{"symbol":"^GSPC"},"timestamp":[1795555800,1795642200],
        "indicators":{"quote":[{"open":[35,36],"high":[37,38],"low":[34,35],"close":[36,null]}]}}],"error":null}}"""
      val zone = ZoneId.of("America/New_York")
      assertTrue(YahooIndexFeed.decode(body, "^GSPC", zone).exists(_.map(b => (b.day.toString, b.close)) == Seq(("2026-11-24", 36d))),
        YahooIndexFeed.decode(body, "^RUT", zone).isLeft)
    },
    test("initializes and refreshes independent histories, keeps stock quotes separate, and serves indexes via REST and MCP") {
      ZIO.scoped {
        for {
          mongo <- ZIO.service[MongoClient]
          http <- ZIO.service[Client]
          suffix = UUID.randomUUID().toString
          ro = Markets.RoBvb.copy(id = MarketId("ro", s"test-$suffix"))
          us = Markets.UsMassive.copy(id = MarketId("us", s"test-$suffix"))
          store = new MarketStore(mongo, Seq(ro, us))
          db <- ZIO.acquireRelease(ZIO.succeed(store.database(ro)))(_.drop().orDie)
          _ <- ZIO.acquireRelease(ZIO.succeed(store.database(us)))(_.drop().orDie)
          layer = ZLayer.succeed(db)
          existing = StockUniverse("stock-universe", "stock-universe", "bvb", end, end, ro.timeZone, Seq("TLV", "BET"))
          _ <- MongoDataRepo.saveStockUniverse(existing).provide(layer)
          _ <- MongoDataRepo.setUniverseIndexes(MarketIndex.forCountry("ro")).provide(layer)
          _ <- MongoDataRepo.replaceDailyQuotes("BET", Seq(Quote(end, 10, 10, 10, 10, 100))).provide(layer)
          index = MarketIndex.forCountry("ro").head
          ranges <- Ref.make(Vector.empty[(LocalDate, LocalDate)])
          _ <- IndexServices.sync(index, "bvb", "BET", end)((from, to) => ranges.update(_ :+ (from -> to))
            .as(Seq(bar(end, 20), bar(end.minusDays(1), 19), bar(end.plusDays(1), 200)))).provide(layer)
          _ <- IndexServices.sync(index, "bvb", "BET", end.plusDays(1))((from, to) => ranges.update(_ :+ (from -> to))
            .as(Seq(bar(end, 21), bar(end.plusDays(1), 22), bar(end.minusDays(1), 0)))).provide(layer)
          failure <- IndexServices.sync(index, "other", "BET", end.plusDays(2))((_, _) => ZIO.succeed(Seq.empty)).provide(layer).exit
          intervals <- ranges.get
          universe <- MongoDataRepo.getStockUniverse.provide(layer)
          stock <- MongoDataRepo.getPriceData("BET").provide(layer)
          stored <- IndexRepo.read("BET").provide(layer)
          app = ApiEndpoints.routes(store, http).toHttpApp
          mcp = McpEndpoints.routes(app).toHttpApp
          base = s"/markets/ro/test-$suffix/indexes"
          catalog <- app.runZIO(Request.get(base)).flatMap(read[Seq[MarketIndex]])
          query <- ZIO.fromEither(URL.decode(s"$base/history?name=bucharest%20exchange%20trading"))
          history <- app.runZIO(Request.get(query)).flatMap(read[IndexServices.History])
          unknownQuery <- ZIO.fromEither(URL.decode(s"$base/history?name=SPX"))
          unknown <- app.runZIO(Request.get(unknownQuery))
          missing <- app.runZIO(Request.get(s"$base/history"))
          pendingQuery <- ZIO.fromEither(URL.decode(s"/markets/us/test-$suffix/indexes/history?name=S%26P%20500"))
          pending <- app.runZIO(Request.get(pendingQuery)).flatMap(read[IndexServices.History])
          rpc = s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_index_history","arguments":{"country":"ro","provider":"test-$suffix","name":"BET"}}}"""
          tool <- mcp.runZIO(Request.post("/mcp", Body.fromString(rpc)).copy(headers = Headers(
            Header.Custom("Content-Type","application/json"), Header.Custom("Accept","application/json, text/event-stream"))))
            .flatMap(_.body.asString)
        } yield assertTrue(intervals == Vector(end.minusMonths(QuotesServices.DefaultHistoryMonths) -> end, end.minusDays(7) -> end.plusDays(1)),
          failure.isFailure, universe == existing.copy(indexes = Seq(index)), stock.quotes.head.c == 10,
          stored.exists(_.bars.map(_.close) == Seq(19, 21, 22)), history.bars.map(_.close) == Seq(19, 21, 22),
          catalog == Seq(index), unknown.status == Status.NotFound, missing.status == Status.BadRequest,
          pending.index.symbol == "SPX", pending.bars.isEmpty, pending.source.isEmpty,
          tool.contains("\"isError\":false"), tool.contains("\"sourceSymbol\":\"BET\""))
      }.provide(MongoClient.live(sys.env.getOrElse("RESEARCH_TEST_MONGODB_URL", "mongodb://127.0.0.1:1")),
        Client.default, AppHealth.layer)
    } @@ TestAspect.ifEnvSet("RESEARCH_TEST_MONGODB_URL")
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
