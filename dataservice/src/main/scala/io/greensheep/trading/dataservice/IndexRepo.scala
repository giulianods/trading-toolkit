package io.greensheep.trading.dataservice

import io.github.zeal18.zio.mongodb.bson.annotations.BsonId
import io.github.zeal18.zio.mongodb.bson.codecs.Codec.*
import io.github.zeal18.zio.mongodb.driver.{MongoDatabase, filters}
import io.github.zeal18.zio.mongodb.driver.model.ReplaceOptions
import io.greensheep.trading.core.types.IndexBar
import io.greensheep.trading.core.utils.TransientRetry
import zio.*

object IndexRepo {
  final case class History(@BsonId symbol: String, source: String, sourceSymbol: String, bars: Seq[IndexBar])

  private def collection(db: MongoDatabase) = db.getCollection[History]("daily-index-quotes")

  def read(symbol: String): ZIO[MongoDatabase, Throwable, Option[History]] =
    ZIO.serviceWithZIO[MongoDatabase](db => collection(db).find(filters.eq("_id", symbol)).runHead)

  def save(history: History): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      collection(db).replaceOne(filters.eq("_id", history.symbol), history, ReplaceOptions(upsert = true))
        .retry(TransientRetry.mongo).unit
    }
}
