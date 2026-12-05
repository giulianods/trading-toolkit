package io.greensheep.trading.service.services

import io.greensheep.trading.core.types.{CashEntry, PortfolioHistory, PortfolioOpening, PortfolioTrade, Quote}
import zio.test.*
import java.time.{Instant, LocalDate}

object ResearchServicesSpec extends ZIOSpecDefault {
  private val first = LocalDate.parse("2026-11-01")
  private val buy = PortfolioTrade("buy", "ABC", "buy", 10, 100, Instant.parse("2026-11-01T12:00:00Z"))
  private def quote(day: LocalDate, close: Double) = Quote(day, close, close, close, close, 100)
  private def valuePortfolio(country: String, trades: Vector[PortfolioTrade], quotes: Map[String, Seq[Quote]], today: LocalDate) =
    PortfolioValuation.value(country, PortfolioHistory(None, trades, Vector.empty), quotes, today, "test")

  override def spec = suite("Portfolio valuation")(
    test("trade history matches scale-ins, partial exits and separate re-entries with ledger P/L") {
      val firstBuy = buy.copy(quantity = 2, price = 100, fees = 2)
      val add = buy.copy(id = "add", quantity = 2, price = 120, fees = 2)
      val partial = buy.copy(id = "partial", side = "sell", quantity = 1, price = 131, fees = 1)
      val exit = buy.copy(id = "exit", side = "sell", quantity = 3, price = 100, fees = 3,
        executedAt = buy.executedAt.plusSeconds(86400))
      val reentry = firstBuy.copy(id = "reentry", executedAt = exit.executedAt)
      val trim = partial.copy(id = "trim", executedAt = exit.executedAt)
      val other = buy.copy(id = "other", ticker = "XYZ")
      val view = valuePortfolio("ro", Vector(firstBuy, other, add, partial, exit, reentry, trim), Map.empty, first.plusDays(1))
      val groups = view.tradeHistory.filter(_.ticker == "ABC")
      val reopened = groups.head
      val prior = groups.last
      assertTrue(groups.size == 2, view.tradeHistory.size == 3,
        prior.fillIds == Vector("buy", "add", "partial", "exit"), prior.closedAt.contains(exit.executedAt),
        prior.boughtQuantity == 4, prior.soldQuantity == 4, prior.remainingQuantity == 0,
        prior.buyCost == 444, prior.sellProceeds == 427, prior.realizedPnl == -17,
        reopened.fillIds == Vector("reentry", "trim"), reopened.closedAt.isEmpty, reopened.remainingQuantity == 1,
        reopened.realizedPnl == 29, view.tradeHistory.map(_.realizedPnl).sum == view.realizedPnl,
        view.positions.find(_.ticker == "ABC").exists(_.quantity == reopened.remainingQuantity))
    },
    test("calendar-day Sharpe, volatility and peak drawdown exclude transfers and include partial sale fees") {
      val start = buy.executedAt
      val fills = Vector(buy.copy(quantity = 2, price = 50),
        buy.copy(id = "win", side = "sell", quantity = 1, price = 61, fees = 1, executedAt = start.plusSeconds(86400)),
        buy.copy(id = "loss", side = "sell", quantity = 1, price = 41, fees = 1, executedAt = start.plusSeconds(172800)))
      val data = PortfolioHistory(Some(PortfolioOpening(100, start)), fills,
        Vector(CashEntry("deposit", "deposit", 100, start.plusSeconds(86400)),
          CashEntry("withdraw", "withdrawal", 20, start.plusSeconds(172801))))
      val quotes = Map("ABC" -> Seq(quote(first, 50), quote(first.plusDays(1), 60)))
      val view = PortfolioValuation.value("us", data, quotes, first.plusDays(2), "test")
      // EOD equity 100, 220, 180. Returns 0%, +10%, -20/220.
      val changes = Vector(0d, 0.1, -20d / 220)
      val mean = changes.sum / 3
      val sd = math.sqrt(changes.map(r => math.pow(r - mean, 2)).sum / 2)
      val p = view.performance
      assertTrue(view.history.map(_.equity) == Seq(100, 220, 180), view.cash == 180, view.totalPnl == 0,
        view.returnPercent.exists(_.abs < BigDecimal("1e-20")), p.winningExits == 1, p.losingExits == 1,
        p.winRatePercent.contains(50), p.winLossRatio.contains(1), p.profitFactor.contains(BigDecimal(1)),
        p.maxDrawdownPercent.exists(v => math.abs(v.toDouble - 100d / 11) < 1e-9),
        p.sharpeRatio.exists(v => math.abs(v - mean / sd * math.sqrt(365.25)) < 1e-9),
        p.annualizedVolatilityPercent.exists(v => math.abs(v - sd * math.sqrt(365.25) * 100) < 1e-9))
    },
    test("zero opening, later funding, flat returns and an empty exit sample") {
      val data = PortfolioHistory(Some(PortfolioOpening(0, buy.executedAt)), Vector.empty,
        Vector(CashEntry("deposit", "deposit", 1200, buy.executedAt.plusSeconds(86400))))
      val v = PortfolioValuation.value("us", data, Map.empty, first.plusDays(3), "test")
      assertTrue(v.cash == 1200, v.totalPnl == 0, v.returnPercent.contains(BigDecimal(0)),
        v.history.head.equity == 0, v.performance.sharpeRatio.isEmpty, v.performance.winLossRatio.isEmpty,
        v.performance.winRatePercent.isEmpty, v.performance.annualizedVolatilityPercent.contains(0))
    },
    test("history never uses future fills or quotes and current positions use last close") {
      val sell = buy.copy(id = "sell", side = "sell", quantity = 5, price = 130, executedAt = buy.executedAt.plusSeconds(86400))
      val quotes = Map("ABC" -> Seq(quote(first.minusDays(1), 500), quote(first, 110), quote(first.plusDays(1), 130)))
      val view = valuePortfolio("ro", Vector(buy, sell), quotes, first.plusDays(1))
      assertTrue(view.currency == "RON", view.cash == 99650, view.equity == 100300,
        view.realizedPnl == 150, view.unrealizedPnl == 150, view.positions.head.currentPrice == 130,
        view.history.map(_.equity) == Seq(BigDecimal(100000), BigDecimal(100100), BigDecimal(100300)),
        view.trades.map(_.id) == Seq("sell", "buy"))
    },
    test("missing or pre-fill quotes use last fill explicitly") {
      val view = valuePortfolio("ca", Vector(buy), Map("ABC" -> Seq(quote(first.minusDays(1), 500))), first)
      assertTrue(view.currency == "CAD", view.equity == 100000,
        view.positions.head.priceSource == "last_fill", view.positions.head.quoteDate.isEmpty,
        view.positions.head.currentPrice == 100)
    },
    test("all supported countries use local currency without changing valuation") {
      val currencies = Seq("us" -> "USD", "ro" -> "RON", "ca" -> "CAD", "de" -> "EUR", "jp" -> "JPY")
      val views = currencies.map { case (country, currency) =>
        val view = valuePortfolio(country, Vector(buy), Map("ABC" -> Seq(quote(first, 110))), first)
        (view, currency)
      }
      assertTrue(views.forall { case (view, currency) =>
        view.currency == currency && view.initialCapital == 100000 && view.cash == 99000 && view.equity == 100100
      })
    },
    test("empty US account has initial equity and no invented history") {
      val view = valuePortfolio("us", Vector.empty, Map.empty, first)
      assertTrue(view.currency == "USD", view.equity == 100000, view.cash == 100000, view.history.isEmpty)
    }
  )
}
