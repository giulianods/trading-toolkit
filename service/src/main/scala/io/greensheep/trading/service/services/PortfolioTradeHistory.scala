package io.greensheep.trading.service.services

import io.greensheep.trading.core.types.PortfolioTrade
import java.time.Instant
import scala.collection.mutable
import zio.json.*

final case class PortfolioTradeGroup(ticker: String, openedAt: Instant, lastFillAt: Instant, closedAt: Option[Instant],
    boughtQuantity: BigDecimal, soldQuantity: BigDecimal, remainingQuantity: BigDecimal, buyCost: BigDecimal,
    sellProceeds: BigDecimal, realizedPnl: BigDecimal, fillIds: Vector[String])
object PortfolioTradeGroup {
  implicit val codec: JsonCodec[PortfolioTradeGroup] = DeriveJsonCodec.gen[PortfolioTradeGroup]
}

/** Match fills while the ledger is replayed, using the ledger's realized P/L on each sale. */
private[services] final class PortfolioTradeHistory {
  private val open = mutable.Map.empty[String, PortfolioTradeGroup]
  private val closed = Vector.newBuilder[PortfolioTradeGroup]

  def record(fill: PortfolioTrade, realizedPnl: BigDecimal): Unit = {
    val group = open.getOrElse(fill.ticker, PortfolioTradeGroup(fill.ticker, fill.executedAt, fill.executedAt, None,
      0, 0, 0, 0, 0, 0, Vector.empty))
    val withFill = group.copy(lastFillAt = fill.executedAt, fillIds = group.fillIds :+ fill.id)
    val gross = fill.quantity * fill.price
    val next = if (fill.side == "buy") {
      withFill.copy(boughtQuantity = group.boughtQuantity + fill.quantity,
        remainingQuantity = group.remainingQuantity + fill.quantity, buyCost = group.buyCost + gross + fill.fees)
    } else {
      withFill.copy(soldQuantity = group.soldQuantity + fill.quantity,
        remainingQuantity = group.remainingQuantity - fill.quantity, sellProceeds = group.sellProceeds + gross - fill.fees,
        realizedPnl = group.realizedPnl + realizedPnl)
    }
    if (next.remainingQuantity == 0) {
      closed += next.copy(closedAt = Some(fill.executedAt))
      open.remove(fill.ticker)
    } else open.update(fill.ticker, next)
  }

  def result(): Vector[PortfolioTradeGroup] =
    (closed.result() ++ open.values).sortBy(g => (g.lastFillAt, g.openedAt, g.fillIds.head)).reverse
}
