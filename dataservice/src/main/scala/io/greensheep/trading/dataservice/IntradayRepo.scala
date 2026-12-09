package io.greensheep.trading.dataservice

import io.github.zeal18.zio.mongodb.bson.annotations.BsonId
import io.github.zeal18.zio.mongodb.bson.codecs.Codec
import io.github.zeal18.zio.mongodb.bson.codecs.Codec.*
import org.bson.BsonType
import io.github.zeal18.zio.mongodb.driver.{MongoDatabase, filters, indexes, updates}
import io.github.zeal18.zio.mongodb.driver.model.UpdateOptions
import io.greensheep.trading.core.types.IntradayBar
import io.greensheep.trading.core.utils.TransientRetry
import java.time.LocalDate
import zio.*
import zio.interop.reactivestreams.*

object IntradayRepo {
  val RetentionDays = 21

  final case class Session(@BsonId id: String, kind: String, symbol: String, day: LocalDate, bars: Map[String, IntradayBar])

  private implicit val barCodec: Codec[IntradayBar] = Codec.derived[IntradayBar]
  private implicit val barsCodec: Codec[Map[String, IntradayBar]] = Codec[Map[String, IntradayBar]](
    (writer, bars, context) => {
      writer.writeStartDocument()
      bars.foreach { case (key, bar) =>
        writer.writeName(key)
        barCodec.encode(writer, bar, context)
      }
      writer.writeEndDocument()
    },
    (reader, context) => {
      val bars = Map.newBuilder[String, IntradayBar]
      reader.readStartDocument()
      while (reader.readBsonType() != BsonType.END_OF_DOCUMENT) {
        val key = reader.readName()
        bars += key -> barCodec.decode(reader, context)
      }
      reader.readEndDocument()
      bars.result()
    }
  )

  private def collection(db: MongoDatabase) = db.getCollection[Session]("intraday-quotes")

  def ensureIndexes: ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      collection(db).createIndex(indexes.asc("kind", "symbol", "day")).retry(TransientRetry.mongo) *>
        collection(db).createIndex(indexes.asc("day")).retry(TransientRetry.mongo).unit
    }

  def purgeBefore(day: LocalDate): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase](db =>
      collection(db).deleteMany(filters.lt("day", day)).retry(TransientRetry.mongo).unit)

  def read(kind: String, symbol: String, from: LocalDate, to: LocalDate): ZIO[MongoDatabase, Throwable, Seq[IntradayBar]] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      collection(db).find(filters.and(filters.eq("kind", kind), filters.eq("symbol", symbol),
        filters.gte("day", from), filters.lte("day", to)))
        .run.toZIOStream().runCollect.map(_.iterator.flatMap(_.bars.valuesIterator).toVector.sortBy(_.start))
    }

  def upsert(kind: String, symbol: String, day: LocalDate, bars: Seq[IntradayBar]): ZIO[MongoDatabase, Throwable, Unit] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      val fields = Seq(updates.set("kind", kind), updates.set("symbol", symbol), updates.set("day", day))
      val unique = bars.distinctBy(_.start).map(bar => updates.set(s"bars.${bar.start.getEpochSecond}", bar))
      collection(db).updateOne(filters.eq("_id", s"$kind:$symbol:$day"),
        updates.combine((fields ++ unique)*), UpdateOptions(upsert = true)).retry(TransientRetry.mongo).unit
    }.when(bars.nonEmpty).unit
}
