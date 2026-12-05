package io.greensheep.trading.service.services

import io.greensheep.trading.core.types.*
import io.greensheep.trading.service.services.ResearchServices.{EquityPoint, PortfolioView, Position}
import zio.json.*
import java.time.{Instant, LocalDate, ZoneOffset}

final case class PortfolioPerformance(sharpeRatio: Option[Double], annualizedVolatilityPercent: Option[Double],
    maxDrawdownPercent: Option[BigDecimal], winningExits: Int, losingExits: Int, flatExits: Int,
    winRatePercent: Option[Double], winLossRatio: Option[Double], profitFactor: Option[BigDecimal])
object PortfolioPerformance { implicit val codec: JsonCodec[PortfolioPerformance] = DeriveJsonCodec.gen[PortfolioPerformance] }

object PortfolioValuation {
  private def date(time: Instant) = time.atZone(ZoneOffset.UTC).toLocalDate
  private final case class Mark(price: BigDecimal, quoteDate: Option[LocalDate])

  def value(country: String, data: PortfolioHistory, quotes: Map[String, Seq[Quote]], today: LocalDate, version: String): PortfolioView = {
    val events = data.events
    val first = data.opening.map(o => date(o.inceptionAt)).orElse(events.headOption.map(e => date(Portfolio.time(e))))
    val byDay = events.groupBy(e => date(Portfolio.time(e)))
    val closes = quotes.iterator.flatMap { case (ticker, series) =>
      series.iterator.filter(q => first.exists(!q.day.isBefore(_)) && !q.day.isAfter(today) && q.c.isFinite && q.c > 0)
        .map(q => (q.day, ticker, BigDecimal(q.c)))
    }.toVector.groupBy(_._1)
    val days = (byDay.keySet ++ closes.keySet ++ first ++ first.map(_ => today)).toVector.sorted
    val history = Vector.newBuilder[EquityPoint]
    if (data.opening.isEmpty) first.foreach(day => history += EquityPoint(day.minusDays(1).toString, data.capital))

    var ledger = PortfolioLedger(data.capital, 0, Vector.empty)
    var marks = Map.empty[String, Mark]
    val exits = Vector.newBuilder[BigDecimal]
    val tradeHistory = new PortfolioTradeHistory
    val returns = Vector.newBuilder[Double]
    var flatDays = 0L
    var priorDay = first
    var equity = data.capital
    var growth = BigDecimal(1)
    var peak = BigDecimal(1)
    var drawdown = BigDecimal(0)
    var netTransfers = BigDecimal(0)
    var measurable = true
    days.foreach { day =>
      val previous = equity
      // Omitted calendar dates carry the preceding mark and have zero return.
      if (previous > 0) flatDays += priorDay.fold(0L)(d => (day.toEpochDay - d.toEpochDay - 1).max(0L))
      priorDay = Some(day)
      var deposits = BigDecimal(0)
      var withdrawals = BigDecimal(0)
      byDay.getOrElse(day, Vector.empty).foreach { event =>
        val next = Portfolio.applyEvent(ledger, event)
        event match {
          case t: PortfolioTrade =>
            marks = marks.updated(t.ticker, Mark(t.price, None))
            val realizedPnl = next.realizedPnl - ledger.realizedPnl
            tradeHistory.record(t, realizedPnl)
            if (t.side == "sell") exits += realizedPnl
          case c: CashEntry if c.kind == "deposit" => deposits += c.amount
          case c: CashEntry if c.kind == "withdrawal" => withdrawals += c.amount
          case _: CashEntry => ()
        }
        ledger = next
      }
      closes.getOrElse(day, Vector.empty).foreach { case (_, ticker, close) =>
        marks = marks.updated(ticker, Mark(close, Some(day)))
      }
      equity = ledger.cash + ledger.holdings.map(h => h.quantity * marks(h.ticker).price).sum
      history += EquityPoint(day.toString, equity)
      netTransfers += deposits - withdrawals
      val invested = previous + deposits
      if (invested > 0) {
        val factor = (equity + withdrawals) / invested
        growth *= factor
        peak = peak.max(growth)
        drawdown = drawdown.max((peak - growth) / peak)
        returns += (factor - 1).toDouble
      } else if (equity + withdrawals != 0) measurable = false
    }

    val positions = ledger.holdings.map { h =>
      val mark = marks(h.ticker)
      val value = h.quantity * mark.price
      Position(h.ticker, h.quantity, h.costBasis / h.quantity, h.costBasis, mark.price, mark.quoteDate.map(_.toString),
        if (mark.quoteDate.isDefined) "close" else "last_fill", value, value - h.costBasis)
    }
    val changes = returns.result()
    val count = changes.size + flatDays
    val mean = if (count > 0) changes.sum / count else 0d
    val deviation = Option.when(measurable && count >= 2) {
      val constant = changes.headOption.forall(r => changes.forall(_ == r) && (flatDays == 0 || r == 0))
      if (constant) 0d else math.sqrt((changes.map(r => math.pow(r - mean, 2)).sum + flatDays * mean * mean) / (count - 1))
    }
    val results = exits.result()
    val wins = results.filter(_ > 0)
    val losses = results.filter(_ < 0)
    val annualizer = math.sqrt(365.25)
    val stats = PortfolioPerformance(
      deviation.filter(_ > 0).map(sd => annualizer * mean / sd),
      deviation.map(_ * annualizer * 100), Option.when(measurable && count > 0)(drawdown * 100),
      wins.size, losses.size, results.size - wins.size - losses.size,
      Option.when(results.nonEmpty)(100d * wins.size / results.size),
      Option.when(losses.nonEmpty)(wins.size.toDouble / losses.size),
      Option.when(losses.nonEmpty)(wins.sum / -losses.sum))
    val currency = Map("ro" -> "RON", "ca" -> "CAD", "de" -> "EUR", "jp" -> "JPY").getOrElse(country, "USD")
    val pnl = equity - data.capital - netTransfers
    PortfolioView(currency, data.capital, ledger.cash, equity, equity - ledger.cash, ledger.realizedPnl,
      positions.map(_.unrealizedPnl).sum, pnl, Option.when(measurable && (count > 0 || data.capital > 0))((growth - 1) * 100),
      positions, data.trades.reverse, history.result(), data.opening.map(_.inceptionAt), version, data.cashEntries.reverse, stats,
      data.capital.bigDecimal.toPlainString, tradeHistory.result())
  }
}
