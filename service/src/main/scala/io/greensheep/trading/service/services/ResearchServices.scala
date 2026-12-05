package io.greensheep.trading.service.services

import io.github.zeal18.zio.mongodb.driver.MongoDatabase
import io.greensheep.trading.core.types.*
import io.greensheep.trading.dataservice.{MongoDataRepo, ResearchRepo, PortfolioRepo}
import zio.*
import zio.http.*
import zio.json.*
import java.time.{Instant, LocalDate, ZoneOffset}
import java.util.UUID

object ResearchServices {
  final case class ReportInput(title: String, markdown: String, asOf: LocalDate, agentName: String)
  object ReportInput { implicit val codec: JsonCodec[ReportInput] = DeriveJsonCodec.gen[ReportInput] }
  final case class ReportView(id: String, title: String, markdown: String, asOf: String, createdAt: String,
      agentName: Option[String])
  object ReportView { implicit val codec: JsonCodec[ReportView] = DeriveJsonCodec.gen[ReportView] }
  final case class Position(ticker: String, quantity: BigDecimal, averageEntryPrice: BigDecimal, costBasis: BigDecimal,
      currentPrice: BigDecimal, quoteDate: Option[String], priceSource: String, marketValue: BigDecimal, unrealizedPnl: BigDecimal)
  object Position { implicit val codec: JsonCodec[Position] = DeriveJsonCodec.gen[Position] }
  final case class EquityPoint(date: String, equity: BigDecimal)
  object EquityPoint { implicit val codec: JsonCodec[EquityPoint] = DeriveJsonCodec.gen[EquityPoint] }
  final case class PortfolioView(currency: String, initialCapital: BigDecimal, cash: BigDecimal, equity: BigDecimal,
      marketValue: BigDecimal, realizedPnl: BigDecimal, unrealizedPnl: BigDecimal, totalPnl: BigDecimal,
      returnPercent: Option[BigDecimal], positions: Seq[Position], trades: Seq[PortfolioTrade], history: Seq[EquityPoint],
      inceptionAt: Option[Instant], version: String, cashEntries: Seq[CashEntry], performance: PortfolioPerformance,
      initialCapitalDecimal: String, tradeHistory: Seq[PortfolioTradeGroup] = Seq.empty,
      account: PortfolioAccount = PortfolioAccount.Default)
  object PortfolioView { implicit val codec: JsonCodec[PortfolioView] = DeriveJsonCodec.gen[PortfolioView] }
  final case class Conflict(message: String) extends Exception(message)

  private def reportView(r: ResearchRepo.Report) =
    ReportView(r.id, r.title, r.markdown, r.asOf, r.createdAt, r.agentName)

  private def validateAgentName(name: String): Unit =
    require(name.nonEmpty && name.length <= 100 && !name.exists(_.isControl),
      "agentName must contain 1-100 characters without control characters")

  def reportAgents: ZIO[MongoDatabase, Throwable, Response] =
    ResearchRepo.reportAgents.map(names => Response.json(names.toJson))

  private def readJson[A: JsonDecoder](req: Request): Task[A] = for {
    _ <- ZIO.fail(new IllegalArgumentException("Content-Type must be application/json"))
      .unless(req.headers.get("Content-Type").exists(_.takeWhile(_ != ';').trim.equalsIgnoreCase("application/json")))
    text <- req.body.asString
    _ <- ZIO.fail(new IllegalArgumentException("Request body must be at most 1 MB")).when(text.length > 1000000)
    value <- ZIO.fromEither(text.fromJson[A]).mapError(e => new IllegalArgumentException(s"Invalid JSON: $e"))
  } yield value

  def reports(req: Request): ZIO[MongoDatabase, Throwable, Response] = for {
    limit <- ZIO.attempt(req.url.queryParams.get("limit").fold(50)(_.toInt))
      .mapError(_ => new IllegalArgumentException("limit must be an integer"))
    _ <- ZIO.attempt(require(limit >= 1 && limit <= 200, "limit must be between 1 and 200"))
    offset <- ZIO.attempt(req.url.queryParams.get("offset").fold(0)(_.toInt))
      .mapError(_ => new IllegalArgumentException("offset must be an integer"))
    _ <- ZIO.attempt(require(offset >= 0 && offset <= 1000000, "offset must be between 0 and 1000000"))
    agentName = req.url.queryParams.get("agentName").map(_.trim)
    _ <- ZIO.attempt(agentName.foreach(validateAgentName))
    rows <- ResearchRepo.reports(limit, offset, agentName)
  } yield Response.json(rows.map(reportView).toJson)

  def report(id: String): ZIO[MongoDatabase, Throwable, Response] =
    ResearchRepo.report(id).someOrFail(new NoSuchElementException("Report not found"))
      .map(r => Response.json(reportView(r).toJson))

  def createReport(req: Request): ZIO[MongoDatabase, Throwable, Response] = for {
    input <- readJson[ReportInput](req)
    agentName = input.agentName.trim
    _ <- ZIO.attempt {
      require(input.title.trim.nonEmpty && input.title.length <= 300, "title must contain 1-300 characters")
      require(input.markdown.trim.nonEmpty && input.markdown.length <= 900000, "markdown must contain 1-900000 characters")
      validateAgentName(agentName)
    }
    now <- Clock.instant
    row = ResearchRepo.Report(UUID.randomUUID.toString, input.title.trim, input.markdown, input.asOf.toString,
      new java.time.format.DateTimeFormatterBuilder().appendInstant(9).toFormatter.format(now), Some(agentName))
    _ <- ResearchRepo.insertReport(row)
  } yield Response.json(reportView(row).toJson).status(Status.Created)

  def portfolios: ZIO[MongoDatabase, Throwable, Response] =
    PortfolioRepo.accounts.map(accounts => Response.json(accounts.toJson))

  def createPortfolio(req: Request): ZIO[MongoDatabase, Throwable, Response] = for {
    input <- readJson[PortfolioAccount](req)
    result <- PortfolioRepo.register(input).mapError(portfolioError)
    (account, created) = result
  } yield Response.json(account.toJson).status(if (created) Status.Created else Status.Ok)

  private def selectedLedger(req: Request): ZIO[MongoDatabase, Throwable, PortfolioRepo.Ledger] =
    PortfolioRepo.ledger(req.url.queryParams.get("portfolioId").getOrElse(PortfolioAccount.Default.id))

  private def portfolioError(error: Throwable): Throwable = error match {
    case e: PortfolioRepo.Conflict => Conflict(e.message)
    case e => e
  }

  def addTrade(req: Request): ZIO[MongoDatabase, Throwable, Response] = for {
    ledger <- selectedLedger(req)
    input <- readJson[PortfolioTrade](req)
    now <- Clock.instant
    _ <- ZIO.attempt(Portfolio.validate(input, now))
    created <- PortfolioRepo.append(input, ledger).mapError(portfolioError)
  } yield Response.json(input.toJson).status(if (created) Status.Created else Status.Ok)

  def editHistory(req: Request): ZIO[MongoDatabase, Throwable, Response] = for {
    ledger <- selectedLedger(req)
    edit <- readJson[HistoryEdit](req)
    version <- PortfolioRepo.edit(edit, ledger).mapError(portfolioError)
  } yield Response.json(Map("version" -> version).toJson)

  def portfolio(country: String, req: Request): ZIO[MongoDatabase, Throwable, Response] = for {
    ledger <- selectedLedger(req)
    snapshot <- PortfolioRepo.snapshot(ledger)
    today <- Clock.instant.map(_.atZone(ZoneOffset.UTC).toLocalDate)
    quotes <- ZIO.foreach(snapshot.history.trades.map(_.ticker).distinct) { ticker =>
      MongoDataRepo.getPriceData(ticker).map(d => ticker -> d.quotes.filter(q => !q.day.isAfter(today)).sortBy(_.day.toEpochDay))
        .catchSome { case _: NoSuchElementException => ZIO.succeed(ticker -> Seq.empty[Quote]) }
    }.map(_.toMap)
    view <- ZIO.attempt(PortfolioValuation.value(country, snapshot.history, quotes, today, snapshot.version))
  } yield Response.json(view.copy(account = ledger.account).toJson)

}
