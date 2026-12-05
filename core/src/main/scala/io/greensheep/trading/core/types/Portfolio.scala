package io.greensheep.trading.core.types

import zio.json.*
import zio.json.ast.Json
import java.time.Instant

private object PortfolioJson {
  // Keep the derived decoder for stored rows and supply API defaults when a field is omitted.
  def withDefaults[A](derived: JsonCodec[A], defaults: (String, Json)*): JsonCodec[A] =
    JsonCodec(derived.encoder, derived.decoder.orElse(JsonDecoder[Json.Obj].mapOrFail { obj =>
      val missing = defaults.filterNot { case (name, _) => obj.get(name).isDefined }
      derived.decoder.fromJsonAST(Json.Obj(obj.fields ++ missing))
    }))
}

final case class PortfolioTrade(id: String, ticker: String, side: String, quantity: BigDecimal,
    price: BigDecimal, executedAt: Instant, fees: BigDecimal = 0, notes: String = "")
object PortfolioTrade {
  implicit val codec: JsonCodec[PortfolioTrade] = PortfolioJson.withDefaults(DeriveJsonCodec.gen[PortfolioTrade],
    "fees" -> Json.Num(0), "notes" -> Json.Str(""))
}

final case class PortfolioOpening(initialCapital: BigDecimal, inceptionAt: Instant)
object PortfolioOpening { implicit val codec: JsonCodec[PortfolioOpening] = DeriveJsonCodec.gen[PortfolioOpening] }

final case class CashEntry(id: String, kind: String, amount: BigDecimal, executedAt: Instant, notes: String = "") {
  def signedAmount: BigDecimal = if (kind == "withdrawal" || kind == "fee") -amount else amount
}
object CashEntry {
  implicit val codec: JsonCodec[CashEntry] = PortfolioJson.withDefaults(DeriveJsonCodec.gen[CashEntry], "notes" -> Json.Str(""))
}

final case class PortfolioHistory(opening: Option[PortfolioOpening], trades: Vector[PortfolioTrade], cashEntries: Vector[CashEntry]) {
  def capital: BigDecimal = opening.fold(Portfolio.InitialCapital)(_.initialCapital)
  // Cash entries precede fills at identical timestamps. Stable sorting preserves statement order within each group.
  def events: Vector[CashEntry | PortfolioTrade] =
    (cashEntries ++ trades).sortBy(Portfolio.time)
}

final case class HistoryEdit(expectedVersion: String, opening: Option[PortfolioOpening] = None,
    trades: Vector[PortfolioTrade] = Vector.empty, removeTradeIds: Vector[String] = Vector.empty,
    cashEntries: Vector[CashEntry] = Vector.empty, removeCashIds: Vector[String] = Vector.empty)
object HistoryEdit {
  implicit val codec: JsonCodec[HistoryEdit] = PortfolioJson.withDefaults(DeriveJsonCodec.gen[HistoryEdit],
    "trades" -> Json.Arr(), "removeTradeIds" -> Json.Arr(), "cashEntries" -> Json.Arr(), "removeCashIds" -> Json.Arr())
}

final case class Holding(ticker: String, quantity: BigDecimal, costBasis: BigDecimal)
object Holding { implicit val codec: JsonCodec[Holding] = DeriveJsonCodec.gen[Holding] }
final case class PortfolioLedger(cash: BigDecimal, realizedPnl: BigDecimal, holdings: Vector[Holding])
object PortfolioLedger { implicit val codec: JsonCodec[PortfolioLedger] = DeriveJsonCodec.gen[PortfolioLedger] }

/** Cash-only, long-only paper ledger. Average cost includes buy fees; sell fees reduce realized P/L. */
object Portfolio {
  val InitialCapital: BigDecimal = 100000

  def time(event: CashEntry | PortfolioTrade): Instant = event match {
    case t: PortfolioTrade => t.executedAt
    case c: CashEntry => c.executedAt
  }

  def applyEvent(state: PortfolioLedger, event: CashEntry | PortfolioTrade): PortfolioLedger = event match {
    case t: PortfolioTrade => applyTrade(state, t)
    case c: CashEntry =>
      val cash = state.cash + c.signedAmount
      require(cash >= 0, s"Insufficient cash for ${c.id}")
      val pnl = if (c.kind == "income" || c.kind == "fee") c.signedAmount else BigDecimal(0)
      state.copy(cash = cash, realizedPnl = state.realizedPnl + pnl)
  }

  def edited(current: PortfolioHistory, edit: HistoryEdit, now: Instant): PortfolioHistory = {
    def merge[A](existing: Vector[A], changes: Vector[A], remove: Vector[String])(id: A => String, at: A => Instant): Vector[A] = {
      val byId = changes.map(v => id(v) -> v).toMap
      val removed = remove.toSet
      val known = existing.iterator.map(id).toSet
      require(byId.size == changes.size && removed.size == remove.size, "Duplicate IDs in history edit")
      require(removed.intersect(byId.keySet).isEmpty, "Cannot remove and update the same ID")
      require(removed.subsetOf(known), "Unknown ID for removal")
      (existing.filterNot(v => removed(id(v))).map(v => byId.getOrElse(id(v), v)) ++
        changes.filterNot(v => known(id(v)))).sortBy(at)
    }
    edit.opening.foreach { o =>
      require(o.initialCapital >= 0 && o.initialCapital <= BigDecimal("1e18") && o.initialCapital.scale <= 8, "Invalid opening capital")
      require(!o.inceptionAt.isAfter(now), "Inception cannot be in the future")
    }
    edit.trades.foreach(validate(_, now))
    edit.cashEntries.foreach { c =>
      require(c.id.matches("[A-Za-z0-9_-]{1,100}"), "Invalid cash entry ID")
      require(Set("deposit", "withdrawal", "income", "fee")(c.kind), "Invalid cash entry kind")
      require(c.amount > 0 && c.amount <= BigDecimal("1e18") && c.amount.scale <= 8, "Invalid cash amount")
      require(!c.executedAt.isAfter(now) && c.notes.length <= 4000, "Invalid cash entry timestamp or notes")
    }
    val result = PortfolioHistory(edit.opening.orElse(current.opening),
      merge(current.trades, edit.trades, edit.removeTradeIds)(_.id, _.executedAt),
      merge(current.cashEntries, edit.cashEntries, edit.removeCashIds)(_.id, _.executedAt))
    result.opening.foreach(o => require(result.trades.headOption.forall(!_.executedAt.isBefore(o.inceptionAt)) &&
      result.cashEntries.headOption.forall(!_.executedAt.isBefore(o.inceptionAt)), "Activity precedes account inception"))
    result
  }

  def validate(trade: PortfolioTrade, now: Instant): Unit = {
    require(trade.id.matches("[A-Za-z0-9_-]{1,100}"), "id must contain 1-100 letters, digits, underscores or hyphens")
    require(trade.ticker.nonEmpty && trade.ticker.length <= 64 && !trade.ticker.exists(_.isWhitespace), "Invalid ticker")
    require(Set("buy", "sell")(trade.side), "side must be buy or sell")
    require(trade.quantity > 0 && trade.quantity <= BigDecimal("1000000000"), "quantity must be positive and at most 1000000000")
    require(trade.price > 0 && trade.price <= BigDecimal("1000000000"), "price must be positive and at most 1000000000")
    require(trade.fees >= 0 && trade.fees <= InitialCapital, "Invalid fees")
    require(trade.quantity.scale <= 8 && trade.price.scale <= 8 && trade.fees.scale <= 8, "Use at most 8 decimal places")
    require(!trade.executedAt.isAfter(now), "executedAt cannot be in the future")
    require(trade.notes.length <= 4000, "notes must be at most 4000 characters")
  }

  def replay(trades: Seq[PortfolioTrade]): PortfolioLedger =
    trades.foldLeft(PortfolioLedger(InitialCapital, 0, Vector.empty))(applyTrade)

  /** Apply one fill to a persisted decimal checkpoint without replaying history. */
  def applyTrade(state: PortfolioLedger, trade: PortfolioTrade): PortfolioLedger = {
      val holding = state.holdings.find(_.ticker == trade.ticker).getOrElse(Holding(trade.ticker, 0, 0))
      val gross = trade.quantity * trade.price
      val (cash, realized, updated) = if (trade.side == "buy") {
        require(state.cash >= gross + trade.fees, "Insufficient cash")
        (state.cash - gross - trade.fees, state.realizedPnl,
          holding.copy(quantity = holding.quantity + trade.quantity, costBasis = holding.costBasis + gross + trade.fees))
      } else {
        require(holding.quantity >= trade.quantity, s"Insufficient shares of ${trade.ticker}")
        val cost = holding.costBasis * trade.quantity / holding.quantity
        val nextCash = state.cash + gross - trade.fees
        require(nextCash >= 0, "Insufficient cash for fees")
        (nextCash, state.realizedPnl + gross - trade.fees - cost,
          holding.copy(quantity = holding.quantity - trade.quantity, costBasis = holding.costBasis - cost))
      }
      state.copy(cash = cash, realizedPnl = realized,
        holdings = (state.holdings.filterNot(_.ticker == trade.ticker) :+ updated).filter(_.quantity > 0).sortBy(_.ticker))
    }
}
