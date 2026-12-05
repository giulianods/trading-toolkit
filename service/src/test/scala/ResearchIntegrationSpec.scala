package io.greensheep.trading.service.services

import io.github.zeal18.zio.mongodb.driver.MongoClient
import io.greensheep.trading.core.types.{CashEntry, HistoryEdit, MarketId, Markets, PortfolioAccount, PortfolioOpening, PortfolioTrade, Quote}
import io.greensheep.trading.dataservice.{MarketStore, MongoDataRepo}
import io.greensheep.trading.service.app.AppHealth
import zio.*
import zio.http.*
import zio.json.*
import zio.test.*
import org.bson.BsonDocument
import java.time.{Instant, LocalDate}
import java.util.UUID

object ResearchIntegrationSpec extends ZIOSpecDefault {
  private val mongoUrl = sys.env.getOrElse("RESEARCH_TEST_MONGODB_URL", "mongodb://127.0.0.1:1")
  private def post(path: String, json: String) = Request.post(path, Body.fromString(json))
    .copy(headers = Headers(Header.Custom("Content-Type", "application/json")))
  private def decode[A: JsonDecoder](response: Response): Task[A] = response.body.asString
    .flatMap(s => ZIO.fromEither(s.fromJson[A]).mapError(e => new RuntimeException(s"${response.status}: $e")))

  override def spec = suite("Reports and portfolio persistence")(
    test("manager portfolios isolate cash, fills, valuation, edits and version tokens in one market") {
      ZIO.scoped {
        for {
          mongo <- ZIO.service[MongoClient]
          http <- ZIO.service[Client]
          provider = "managers-" + UUID.randomUUID.toString
          market = Markets.RoBvb.copy(id = MarketId("ro", provider))
          other = Markets.RoBvb.copy(id = MarketId("ro", provider + "-other"))
          store = new MarketStore(mongo, Seq(market, other))
          db <- ZIO.acquireRelease(ZIO.succeed(store.database(market)))(_.drop().orDie)
          _ <- ZIO.acquireRelease(ZIO.succeed(store.database(other)))(_.drop().orDie)
          rest = ApiEndpoints.routes(store, http).toHttpApp
          mcp = McpEndpoints.routes(rest).toHttpApp
          base = s"/markets/ro/$provider"
          read = (suffix: String) => ZIO.fromEither(URL.decode(s"$base$suffix")).flatMap(url => rest.runZIO(Request.get(url)))
          write = (suffix: String, body: String) => ZIO.fromEither(URL.decode(s"$base$suffix")).flatMap(url =>
            rest.runZIO(post(s"$base/portfolio", body).copy(url = url)))
          call = (name: String, args: String) => mcp.runZIO(post("/mcp",
            s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":{$args}}}""")
            .copy(headers = Headers(Header.Custom("Content-Type","application/json"),
              Header.Custom("Accept","application/json, text/event-stream")))).flatMap(_.body.asString)
          mktArgs = s""""country":"ro","provider":"$provider""""
          trend = PortfolioAccount("trend", "Trend manager", Some("Momentum"))
          value = PortfolioAccount("value", "Value manager")
          trade = PortfolioTrade("same-id", "TLV", "buy", 5, 10, Instant.parse("2025-05-01T10:00:00Z"))
          before <- write("/portfolio/trades", trade.copy(quantity = 1).toJson)
          trendCreated <- call("create_portfolio", s"""$mktArgs,"body":${trend.toJson}""")
          valueCreated <- write("/portfolios", value.toJson)
          identical <- write("/portfolios", trend.toJson)
          duplicate <- write("/portfolios", trend.copy(name = "Other name").toJson)
          reserved <- write("/portfolios", PortfolioAccount.Default.toJson)
          list <- read("/portfolios").flatMap(decode[Seq[PortfolioAccount]])
          otherList <- rest.runZIO(Request.get(s"/markets/ro/${other.id.provider}/portfolios")).flatMap(decode[Seq[PortfolioAccount]])
          emptyTrend <- read("/portfolio?portfolioId=trend").flatMap(decode[ResearchServices.PortfolioView])
          emptyValue <- read("/portfolio?portfolioId=value").flatMap(decode[ResearchServices.PortfolioView])
          edit = s"""{"expectedVersion":"${emptyTrend.version}","opening":{"initialCapital":200,"inceptionAt":"${trade.executedAt.minusSeconds(1)}"},"cashEntries":[{"id":"wire","kind":"deposit","amount":25,"executedAt":"${trade.executedAt}"}]}"""
          wrongLedger <- write("/portfolio/history?portfolioId=value", edit)
          applied <- call("edit_portfolio_history", s"""$mktArgs,"portfolioId":"trend","body":$edit""")
          shortFill = s"""{"id":"same-id","ticker":"TLV","side":"buy","quantity":5,"price":10,"executedAt":"${trade.executedAt}"}"""
          trendFill <- call("post_markets_country_provider_portfolio_trades", s"""$mktArgs,"portfolioId":"trend","body":$shortFill""")
          valueFill <- write("/portfolio/trades?portfolioId=value", trade.copy(quantity = 12).toJson)
          unknown <- write("/portfolio/trades?portfolioId=typo", trade.toJson)
          _ <- MongoDataRepo.replaceDailyQuotes("TLV", Seq(Quote(LocalDate.parse("2025-05-02"), 12, 12, 12, 12, 100)))
            .provide(ZLayer.succeed(db))
          trendView <- read("/portfolio?portfolioId=trend").flatMap(decode[ResearchServices.PortfolioView])
          valueView <- read("/portfolio?portfolioId=value").flatMap(decode[ResearchServices.PortfolioView])
          defaultView <- read("/portfolio").flatMap(decode[ResearchServices.PortfolioView])
          toolsList <- call("list_portfolios", mktArgs)
        } yield assertTrue(before.status == Status.Created, valueCreated.status == Status.Created,
          trendCreated.contains("\"status\":201"), identical.status == Status.Ok, duplicate.status == Status.Conflict,
          reserved.status == Status.BadRequest, list == Seq(PortfolioAccount.Default, trend, value),
          otherList == Seq(PortfolioAccount.Default), emptyTrend.version != emptyValue.version, emptyTrend.trades.isEmpty,
          wrongLedger.status == Status.Conflict, applied.contains("\"isError\":false"), trendFill.contains("\"status\":201"),
          valueFill.status == Status.Created, unknown.status == Status.NotFound, toolsList.contains("Trend manager"),
          trendView.account == trend, trendView.cash == 175, trendView.equity == 235, trendView.cashEntries.size == 1,
          trendView.tradeHistory.head.remainingQuantity == 5, trendView.history.last.equity == 235,
          valueView.account == value, valueView.cash == 99880, valueView.equity == 100024,
          valueView.cashEntries.isEmpty, valueView.trades.map(_.quantity) == Seq(BigDecimal(12)),
          defaultView.account == PortfolioAccount.Default, defaultView.trades.map(_.quantity) == Seq(BigDecimal(1)),
          defaultView.version == "0-1")
      }.provide(MongoClient.live(mongoUrl), Client.default, AppHealth.layer)
    },
    test("agent reconstructs a statement, corrects and removes old fills, and continues from the rebuilt balance") {
      ZIO.scoped {
        for {
          mongo <- ZIO.service[MongoClient]
          http <- ZIO.service[Client]
          provider = "statement-" + UUID.randomUUID.toString
          market = Markets.UsMassive.copy(id = MarketId("us", provider))
          store = new MarketStore(mongo, Seq(market))
          _ <- ZIO.acquireRelease(ZIO.succeed(store.database(market)))(_.drop().orDie)
          rest = ApiEndpoints.routes(store, http).toHttpApp
          mcp = McpEndpoints.routes(rest).toHttpApp
          path = s"/markets/us/$provider/portfolio"
          read = rest.runZIO(Request.get(path)).flatMap(decode[ResearchServices.PortfolioView])
          start = Instant.parse("2025-01-01T10:00:00Z")
          late = PortfolioTrade("late", "XYZ", "buy", 2, 10, start.plusSeconds(86400))
          _ <- rest.runZIO(post(s"$path/trades", late.toJson))
          before <- read
          early = late.copy(id = "early", price = 8, executedAt = start)
          sale = late.copy(id = "sale", side = "sell", quantity = 1, price = 15, fees = 1, executedAt = late.executedAt.plusSeconds(60))
          input = HistoryEdit(before.version, Some(PortfolioOpening(30, start)), Vector(sale, early),
            cashEntries = Vector(CashEntry("wire", "deposit", 20, start)))
          rpc = s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"edit_portfolio_history","arguments":{"country":"us","provider":"$provider","body":${input.toJson}}}}"""
          tool <- mcp.runZIO(post("/mcp", rpc).copy(headers = Headers(Header.Custom("Content-Type","application/json"),
            Header.Custom("Accept","application/json, text/event-stream")))).flatMap(_.body.asString)
          imported <- read
          edit = (e: HistoryEdit) => rest.runZIO(post(s"$path/history", e.toJson))
          stale <- edit(input)
          _ <- edit(HistoryEdit(imported.version, trades = Vector(early.copy(price = 9))))
          corrected <- read
          duplicate <- rest.runZIO(post(s"$path/trades", early.copy(price = 9).toJson))
          original <- rest.runZIO(post(s"$path/trades", early.toJson))
          _ <- edit(HistoryEdit(corrected.version, removeTradeIds = Vector(early.id)))
          removed <- read
          retry <- rest.runZIO(post(s"$path/trades", early.toJson))
          invalid <- edit(HistoryEdit(removed.version, removeTradeIds = Vector(late.id), removeCashIds = Vector("wire")))
          inception <- edit(HistoryEdit(removed.version, opening = Some(PortfolioOpening(30, sale.executedAt))))
          afterFailure <- read
          continued <- rest.runZIO(post(s"$path/trades", sale.copy(id = "final", price = 20).toJson))
          finalView <- read
        } yield assertTrue(tool.contains("\"isError\":false"), stale.status == Status.Conflict,
          imported.inceptionAt.contains(start), imported.initialCapital == 30, imported.cash == 28, imported.equity == 73,
          imported.positions.head.quantity == 3, imported.positions.head.costBasis == 27, imported.realizedPnl == 5,
          imported.totalPnl == 23, imported.trades.map(_.id) == Seq("sale", "late", "early"), imported.cashEntries.size == 1,
          corrected.cash == 26, corrected.positions.head.costBasis == BigDecimal("28.5"),
          duplicate.status == Status.Ok, original.status == Status.Conflict, retry.status == Status.Conflict,
          removed.cash == 44, removed.positions.head.quantity == 1, afterFailure == removed,
          invalid.status == Status.BadRequest, inception.status == Status.BadRequest, continued.status == Status.Created,
          finalView.positions.isEmpty, finalView.cash == 63, finalView.performance.winningExits == 2)
      }.provide(MongoClient.live(mongoUrl), Client.default, AppHealth.layer)
    },
    test("REST/MCP writes persist, isolate markets, reject invalid fills and safely retry concurrent updates") {
      ZIO.scoped {
        for {
          mongo <- ZIO.service[MongoClient]
          http <- ZIO.service[Client]
          suffix = UUID.randomUUID.toString
          us = Markets.UsMassive.copy(id = MarketId("us", s"test-$suffix"))
          ro = Markets.RoBvb.copy(id = MarketId("ro", s"test-$suffix"))
          store = new MarketStore(mongo, Seq(us, ro))
          db <- ZIO.acquireRelease(ZIO.succeed(store.database(us)))(_.drop().orDie)
          _ <- ZIO.acquireRelease(ZIO.succeed(store.database(ro)))(_.drop().orDie)
          app = ApiEndpoints.routes(store, http).toHttpApp
          mcp = McpEndpoints.routes(app).toHttpApp
          path = s"/markets/us/test-$suffix"
          roPath = s"/markets/ro/test-$suffix"
          empty <- app.runZIO(Request.get(s"$path/portfolio")).flatMap(decode[ResearchServices.PortfolioView])
          _ <- db.getCollection[BsonDocument]("reports").insertOne(BsonDocument.parse(
            """{"_id":"legacy","title":"Legacy","markdown":"# Legacy","asOf":"2026-10-31","createdAt":"2026-10-31T12:00:00.000000000Z"}"""))
          report1 <- app.runZIO(post(s"$path/reports", """{"title":"First","markdown":"# First","asOf":"2026-11-01","agentName":" Alpha & Beta "}"""))
          _ <- ZIO.sleep(2.millis)
          rpc = s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"post_markets_country_provider_reports","arguments":{"country":"us","provider":"test-$suffix","body":{"title":"Second","markdown":"## Latest","asOf":"2026-11-02","agentName":"Scout"}}}}"""
          report2 <- mcp.runZIO(post("/mcp", rpc).copy(headers = Headers(Header.Custom("Content-Type", "application/json"), Header.Custom("Accept", "application/json, text/event-stream"))))
          rpcBody <- report2.body.asString
          reports <- app.runZIO(Request.get(s"$path/reports")).flatMap(decode[Seq[ResearchServices.ReportView]])
          agents <- app.runZIO(Request.get(s"$path/report-agents")).flatMap(decode[Seq[String]])
          otherAgents <- app.runZIO(Request.get(s"$roPath/report-agents")).flatMap(decode[Seq[String]])
          filteredUrl <- ZIO.fromEither(URL.decode(s"$path/reports?agentName=Alpha%20%26%20Beta&limit=1"))
          filtered <- app.runZIO(Request.get(filteredUrl))
            .flatMap(decode[Seq[ResearchServices.ReportView]])
          missingAgent <- app.runZIO(post(s"$path/reports", """{"title":"Missing","markdown":"Missing","asOf":"2026-11-01"}"""))
          detail <- app.runZIO(Request.get(s"$path/reports/${reports.head.id}")).flatMap(decode[ResearchServices.ReportView])
          otherReports <- app.runZIO(Request.get(s"$roPath/reports")).flatMap(decode[Seq[ResearchServices.ReportView]])
          buy = PortfolioTrade("fill-1", "ABC", "buy", 10, 100, Instant.parse("2026-11-01T12:00:00Z"), 2)
          fills <- ZIO.foreachPar(1 to 4)(_ => app.runZIO(post(s"$path/portfolio/trades", buy.toJson)))
          conflict <- app.runZIO(post(s"$path/portfolio/trades", buy.copy(price = 101).toJson))
          oversell <- app.runZIO(post(s"$path/portfolio/trades", buy.copy(id = "oversell", side = "sell", quantity = 11).toJson))
          tooEarly <- app.runZIO(post(s"$path/portfolio/trades", buy.copy(id = "early", executedAt = buy.executedAt.minusSeconds(1)).toJson))
          invalid <- app.runZIO(post(s"$path/reports", """{"title":"","markdown":"","asOf":"no"}"""))
          _ <- MongoDataRepo.replaceDailyQuotes("ABC", Seq(Quote(LocalDate.parse("2026-11-02"), 120, 120, 120, 120, 100))).provide(ZLayer.succeed(db))
          snapshot <- app.runZIO(Request.get(s"$path/portfolio")).flatMap(decode[ResearchServices.PortfolioView])
          other <- app.runZIO(Request.get(s"$roPath/portfolio")).flatMap(decode[ResearchServices.PortfolioView])
          reloaded <- ApiEndpoints.routes(new MarketStore(mongo, Seq(us)), http).toHttpApp.runZIO(Request.get(s"$path/portfolio")).flatMap(decode[ResearchServices.PortfolioView])
        } yield assertTrue(empty.cash == 100000, empty.trades.isEmpty,
          report1.status == Status.Created, rpcBody.contains("Second"), !rpcBody.contains("\"isError\":true"),
          reports.map(_.title) == Seq("Second", "First", "Legacy"), reports.last.agentName.isEmpty,
          detail.markdown == "## Latest", otherReports.isEmpty,
          agents == Seq("Alpha & Beta", "Scout"), otherAgents.isEmpty, filtered.map(_.title) == Seq("First"),
          detail.agentName.contains("Scout"), missingAgent.status == Status.BadRequest,
          fills.count(_.status == Status.Created) == 1, fills.count(_.status == Status.Ok) == 3,
          conflict.status == Status.Conflict, oversell.status == Status.BadRequest, tooEarly.status == Status.BadRequest,
          invalid.status == Status.BadRequest, snapshot.trades.size == 1, snapshot.cash == 98998,
          snapshot.equity == 100198, snapshot.positions.head.currentPrice == 120,
          other.trades.isEmpty, other.cash == 100000, other.currency == "RON", reloaded == snapshot)
      }.provide(MongoClient.live(mongoUrl), Client.default, AppHealth.layer)
    }
  ) @@ TestAspect.ifEnvSet("RESEARCH_TEST_MONGODB_URL") @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
}
