package io.greensheep.trading.service.services

import io.github.zeal18.zio.mongodb.driver.MongoClient
import io.greensheep.trading.core.types.{IntradayBar, MarketId, Markets}
import io.greensheep.trading.dataservice.{IntradayRepo, MarketStore}
import io.greensheep.trading.service.app.AppHealth
import java.time.ZoneId
import java.util.UUID
import zio.*
import zio.http.*
import zio.test.*

object IntradayServicesSpec extends ZIOSpecDefault {
  def spec = suite("intraday quotes")(
    test("updates bars by timestamp, expires old sessions, and reads stock and index quotes through MCP") {
      ZIO.scoped {
        for {
          mongo <- ZIO.service[MongoClient]
          http <- ZIO.service[Client]
          provider = s"test-${UUID.randomUUID()}"
          market = Markets.RoBvb.copy(id = MarketId("ro", provider))
          store = new MarketStore(mongo, Seq(market))
          db <- ZIO.acquireRelease(ZIO.succeed(store.database(market)))(_.drop().orDie)
          now <- Clock.instant
          zone = ZoneId.of(market.timeZone)
          today = now.atZone(zone).toLocalDate
          stale = today.minusDays(21)
          start = today.atTime(10, 0).atZone(zone).toInstant
          first = IntradayBar(start, 5, 6, 4, 5, Some(100L))
          second = first.copy(start = start.plusSeconds(300), volume = Some(200L))
          correction = first.copy(close = 6, volume = Some(150L))
          index = first.copy(volume = None)
          remaining <- (for {
            _ <- IntradayRepo.ensureIndexes
            _ <- IntradayRepo.upsert("stock", "TLV", stale, Seq(first.copy(start = stale.atStartOfDay(zone).toInstant)))
            _ <- IntradayRepo.upsert("stock", "TLV", today, Seq(second, first))
            _ <- IntradayRepo.upsert("stock", "TLV", today, Seq(correction))
            _ <- IntradayRepo.upsert("index", "BET", today, Seq(index))
            _ <- IntradayRepo.purgeBefore(today.minusDays(20))
            bars <- IntradayRepo.read("stock", "TLV", stale, today)
          } yield bars).provide(ZLayer.succeed(db))
          app = McpEndpoints.routes(ApiEndpoints.routes(store, http).toHttpApp).toHttpApp
          stock <- call(app, "get_intraday_stock_quotes", s"""{"country":"ro","provider":"$provider","ticker":"tlv","days":21}""")
          benchmark <- call(app, "get_intraday_index_quotes", s"""{"country":"ro","provider":"$provider","name":"BET"}""")
          invalid <- call(app, "get_intraday_stock_quotes", s"""{"country":"ro","provider":"$provider","ticker":"TLV","days":22}""")
        } yield assertTrue(
          remaining == Seq(correction, second),
          stock.contains("\"isError\":false"), stock.contains("\"volume\":150"), stock.contains("\"volume\":200"),
          benchmark.contains("\"isError\":false"), benchmark.contains("\"symbol\":\"BET\""),
          !benchmark.contains("\"volume\""), invalid.contains("\"code\":-32602")
        )
      }.provide(MongoClient.live(sys.env.getOrElse("RESEARCH_TEST_MONGODB_URL", "mongodb://127.0.0.1:1")),
        Client.default, AppHealth.layer)
    } @@ TestAspect.ifEnvSet("RESEARCH_TEST_MONGODB_URL")
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)

  private def call[R](app: HttpApp[R], tool: String, arguments: String): ZIO[R, Throwable, String] = {
    val body = s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}"""
    val request = Request.post("/mcp", Body.fromString(body)).copy(headers = Headers(
      Header.Custom("Content-Type", "application/json"), Header.Custom("Accept", "application/json, text/event-stream")))
    app.runZIO(request).flatMap(_.body.asString)
  }
}
