package io.greensheep.trading.service.app

import cron4zio.*
import com.cronutils.model.Cron
import com.cronutils.model.time.ExecutionTime
import io.finnhub.client.FinnhubClient
import io.github.zeal18.zio.mongodb.driver.MongoDatabase
import io.greensheep.providers.bvb.BvbClient
import io.greensheep.providers.eodhd.EodhdClient
import io.greensheep.providers.jquants.JquantsClient
import io.greensheep.providers.massive.MassiveAsyncApi
import io.greensheep.providers.xetra.XetraClient
import io.greensheep.trading.core.types.MarketDefinition
import io.greensheep.trading.dataservice.MongoDataRepo
import io.greensheep.trading.service.services.{AlpacaQuotesServices, BvbQuotesServices, EodhdQuotesServices, FiancialsServices, FinnhubServices, JquantsQuotesServices, QuotesServices, ScreenerServices, XetraQuotesServices}
import zio.*
import zio.http.Client

import java.time.{Instant, ZoneId}

object CronJobs {

  private val localZone: ZoneId = ZoneId.systemDefault()

  // cron4zio 1.0.0 attaches the target zone to the server's local time,
  // shifting jobs when the two zones differ. Convert the instant instead.
  private[app] def nextRunDelay(cron: Cron, zone: ZoneId, now: Instant): Duration = {
    val next = ExecutionTime.forCron(cron).nextExecution(now.atZone(zone))
      .orElseThrow(() => new IllegalArgumentException(s"Cannot generate next run for ${cron.asString()} in $zone"))
    Duration.fromJava(java.time.Duration.between(now, next.toInstant))
  }

  private[app] def sleepUntilNextRun(cron: Cron, zone: ZoneId): Task[Unit] =
    Clock.instant.flatMap(now => ZIO.attempt(nextRunDelay(cron, zone, now))).flatMap(ZIO.sleep(_))

  def guarded[R](name: String, job: ZIO[R, Throwable, Unit]): ZIO[R & AppHealth, Nothing, Unit] =
    AppHealth.tryStart(name).flatMap {
      case false =>
        ZIO.logWarning(s"Skipping $name because a previous run is still in progress")
      case true =>
        job
          .tap(_ => AppHealth.finishSuccess(name) *> ZIO.logInfo(s"Job $name completed"))
          .catchAll { error =>
            AppHealth.finishFailure(name, error.getMessage) *>
              ZIO.logError(s"Job $name failed: ${error.getMessage}")
          }
          .onInterrupt(AppHealth.finishFailure(name, "interrupted"))
    }

  def required[R](name: String, job: ZIO[R, Throwable, Unit]): ZIO[R & AppHealth, Throwable, Unit] =
    AppHealth.tryStart(name).flatMap {
      case false => ZIO.fail(new IllegalStateException(s"Job $name is already running"))
      case true => job.tap(_ => AppHealth.finishSuccess(name))
        .tapError(error => AppHealth.finishFailure(name, error.getMessage))
        .onInterrupt(AppHealth.finishFailure(name, "interrupted"))
    }

  private def supervised[R](
      name: String,
      cron: String,
      job: ZIO[R, Throwable, Unit],
      zone: ZoneId = localZone
  ): URIO[R & AppHealth, Unit] =
    (sleepUntilNextRun(unsafeParse(cron), zone) *> guarded(name, job))
      .catchAllCause(cause => ZIO.logErrorCause(s"Cron fiber $name stopped", cause))
      .forever
      .forkDaemon
      .unit

  def startPriceProfile[R](market: MarketDefinition, refresh: ZIO[R, Throwable, Unit]): URIO[R & AppHealth, Unit] =
    AppHealth.markCronStarted *> supervised(market.id.job("quotes"), market.cron.quotes, refresh, ZoneId.of(market.timeZone))

  def startIntradayProfile[R](market: MarketDefinition, refresh: ZIO[R, Throwable, Unit]): URIO[R & AppHealth, Unit] = {
    val name = market.id.job("intraday")
    (guarded(name, refresh) *> supervised(name, "0 0/5 * * * ?", refresh, ZoneId.of(market.timeZone)))
      .forkDaemon.unit
  }

  def startIndexProfile[R](market: MarketDefinition, refresh: ZIO[R, Throwable, Unit]): URIO[R & AppHealth, Unit] =
    supervised(market.id.job("indexes"), market.cron.quotes, refresh, ZoneId.of(market.timeZone))

  def startFinancialProfile[R](market: MarketDefinition, refresh: ZIO[R, Throwable, Unit]): URIO[R & AppHealth, Unit] =
    if (market.sources.financials != "finnhub") ZIO.unit
    else AppHealth.markCronStarted *> supervised(market.id.job("financials"),
      market.cron.financials.getOrElse(market.cron.quotes), refresh, ZoneId.of(market.timeZone))

  def start(
      market: MarketDefinition
  ): ZIO[MongoDatabase & MassiveAsyncApi & AppHealth & FinnhubClient & Client & Scope, Throwable, Unit] = {
    val quotes = market.id.job("quotes")
    val splits = market.id.job("splits")
    val clean = market.id.job("clean")
    val screens = market.id.job("screens")
    val financials = market.id.job("financials")
    val marketZone = ZoneId.of(market.timeZone)
    for {
      _ <- AppHealth.markCronStarted
      _ <- ZIO.logInfo(s"Quote maintenance for ${market.id.id} scheduled in $marketZone")
      _ <- supervised(
        quotes,
        market.cron.quotes,
        QuotesServices.DailyQuotesRetrieval *> guarded(screens, ScreenerServices.latestSessionScreenerTask),
        marketZone
      )
      _ <- supervised(splits, market.cron.splits, rectifyRecentSplits, marketZone)
      _ <- market.cron.clean match {
        case Some(expr) =>
          supervised(clean, expr, QuotesServices.nightlyHygiene *> guarded(screens, ScreenerServices.latestSessionScreenerTask), marketZone)
        case None =>
          ZIO.logInfo(s"Skipping clean cron for ${market.id.id}")
      }
      _ <- market.cron.financials match {
        case Some(expr) if market.hasFinancials =>
          supervised(financials, expr, FiancialsServices.updateFinancials())
        case _ =>
          ZIO.logInfo(s"Skipping financials cron for ${market.id.id}")
      }
    } yield ()
  }

  def startAlpaca(market: MarketDefinition, financialsEnabled: Boolean)
      : ZIO[MongoDatabase & AppHealth & FinnhubClient & Client & MassiveAsyncApi & Scope, Nothing, Unit] = {
    val zone = ZoneId.of(market.timeZone)
    for {
      _ <- AppHealth.markCronStarted
      _ <- ZIO.logInfo(s"Quote refresh for ${market.id.id} scheduled in $zone")
      _ <- supervised(market.id.job("quotes"), market.cron.quotes, AlpacaQuotesServices.refresh(market), zone)
      _ <- ZIO.foreachDiscard(market.cron.financials.filter(_ => financialsEnabled)) { expr =>
        supervised(market.id.job("financials"), expr, FiancialsServices.updateFinancials(), zone)
      }
    } yield ()
  }

  def startFinnhub(market: MarketDefinition): URIO[MongoDatabase & FinnhubClient & Client & Scope & AppHealth, Unit] = {
    val zone = ZoneId.of(market.timeZone)
    // One guard prevents scheduled refreshes from overlapping the initial backfill.
    AppHealth.markCronStarted *>
      supervised(market.id.job("initialization"), market.cron.quotes,
        FinnhubServices.refreshQuotes(market) *> guarded(market.id.job("financials"), FinnhubServices.refreshFinancials), zone)
  }

  def startBvb(
      market: MarketDefinition
  ): ZIO[MongoDatabase & BvbClient & Client & AppHealth, Throwable, Unit] = {
    val quotes = market.id.job("quotes")
    val screens = market.id.job("screens")
    for {
      _ <- AppHealth.markCronStarted
      _ <- ZIO.logInfo(s"Cron jobs for ${market.id.id} scheduled in local zone $localZone")
      _ <- supervised(quotes, market.cron.quotes, BvbQuotesServices.dailyQuotesRetrieval)
      _ <- ZIO.logInfo(s"Skipping splits cron for ${market.id.id}")
      _ <- ZIO.logInfo(s"Skipping financials cron for ${market.id.id}")
      _ <- supervised(screens, market.cron.screens, ScreenerServices.ScreenerTask)
    } yield ()
  }

  def startXetra(
      market: MarketDefinition
  ): ZIO[MongoDatabase & XetraClient & Client & AppHealth, Throwable, Unit] = {
    val quotes = market.id.job("quotes")
    val screens = market.id.job("screens")
    for {
      _ <- AppHealth.markCronStarted
      _ <- ZIO.logInfo(s"Cron jobs for ${market.id.id} scheduled in local zone $localZone")
      _ <- supervised(quotes, market.cron.quotes, XetraQuotesServices.dailyQuotesRetrieval)
      _ <- ZIO.logInfo(s"Skipping splits cron for ${market.id.id}")
      _ <- ZIO.logInfo(s"Skipping financials cron for ${market.id.id}")
      _ <- supervised(screens, market.cron.screens, ScreenerServices.ScreenerTask)
    } yield ()
  }

  def startJquants(
      market: MarketDefinition
  ): ZIO[MongoDatabase & JquantsClient & Client & AppHealth, Throwable, Unit] = {
    val quotes = market.id.job("quotes")
    val screens = market.id.job("screens")
    for {
      _ <- AppHealth.markCronStarted
      _ <- ZIO.logInfo(s"Cron jobs for ${market.id.id} scheduled in local zone $localZone")
      _ <- supervised(quotes, market.cron.quotes, JquantsQuotesServices.dailyQuotesRetrieval)
      _ <- ZIO.logInfo(s"Skipping splits cron for ${market.id.id}")
      _ <- ZIO.logInfo(s"Skipping financials cron for ${market.id.id}")
      _ <- supervised(screens, market.cron.screens, ScreenerServices.ScreenerTask)
    } yield ()
  }

  def startEodhd(market: MarketDefinition): URIO[MongoDatabase & EodhdClient & Client & AppHealth, Unit] = {
    val zone = ZoneId.of(market.timeZone)
    AppHealth.markCronStarted *>
      ZIO.logInfo(s"Quote refresh for ${market.id.id} scheduled in $zone") *>
      supervised(market.id.job("quotes"), market.cron.quotes, EodhdQuotesServices.refresh(market), zone)
  }

  private def rectifyRecentSplits: ZIO[MongoDatabase & MassiveAsyncApi, Throwable, Unit] =
    ZIO.suspendSucceed {
      val end = QuotesServices.latestMassiveDate()
      for {
        universe <- MongoDataRepo.getStockUniverse
        lag = java.time.temporal.ChronoUnit.DAYS.between(universe.lastUpdateQuotes, end)
        _ <- if (lag > QuotesServices.ApiResetMaxQuoteLagDays)
          ZIO.logWarning(
            s"Skipping splits rectify while quotes are ${lag}d behind (lastUpdateQuotes=${universe.lastUpdateQuotes})"
          )
        else
          QuotesServices.rectifySplits(end.minusDays(13), end)
      } yield ()
    }
}
