package io.greensheep.trading.core.types

import zio.json.*

final case class PortfolioAccount(id: String, name: String, strategy: Option[String] = None)

object PortfolioAccount {
  implicit val codec: JsonCodec[PortfolioAccount] = DeriveJsonCodec.gen[PortfolioAccount]
  val Default: PortfolioAccount = PortfolioAccount("default", "Default portfolio")

  def validateId(id: String): Unit =
    require(id.matches("[a-z0-9][a-z0-9-]{0,39}"), "Portfolio ID must contain 1–40 lowercase letters, digits or hyphens and begin with a letter or digit")

  def validateNew(account: PortfolioAccount): PortfolioAccount = {
    val normalized = account.copy(name = account.name.trim, strategy = account.strategy.map(_.trim).filter(_.nonEmpty))
    validateId(normalized.id)
    require(normalized.id != Default.id, "The default portfolio already belongs to this market")
    require(normalized.name.nonEmpty && normalized.name.length <= 100 && !normalized.name.exists(_.isControl),
      "Portfolio name must contain 1–100 characters without control characters")
    require(normalized.strategy.forall(s => s.length <= 300 && !s.exists(_.isControl)),
      "Strategy must contain at most 300 characters without control characters")
    normalized
  }
}
