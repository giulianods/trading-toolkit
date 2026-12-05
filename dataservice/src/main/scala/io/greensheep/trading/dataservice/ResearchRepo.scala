package io.greensheep.trading.dataservice

import io.github.zeal18.zio.mongodb.bson.annotations.BsonId
import io.github.zeal18.zio.mongodb.bson.codecs.Codec.*
import io.github.zeal18.zio.mongodb.driver.{MongoDatabase, filters}
import io.github.zeal18.zio.mongodb.driver.model.ReplaceOptions
import io.github.zeal18.zio.mongodb.driver.sorts.Sort
import org.bson.{BsonDocument, BsonString}
import zio.*
import zio.interop.reactivestreams.*

/** Kept in each profile's database. JSON payloads preserve decimal ledger values exactly. */
object ResearchRepo {
  final case class Report(id: String, title: String, markdown: String, asOf: String, createdAt: String,
      agentName: Option[String])
  final case class Ledger(@BsonId id: String, revision: Long, json: String)
  object Ledger {
    implicit val codec: io.github.zeal18.zio.mongodb.bson.codecs.Codec[Ledger] =
      io.github.zeal18.zio.mongodb.bson.codecs.Codec.derived[Ledger]
  }

  def reportAgents: ZIO[MongoDatabase, Throwable, Seq[String]] =
    ZIO.serviceWithZIO[MongoDatabase](_.getCollection[String]("reports").distinct("agentName")
      .run.toZIOStream().runCollect.map(_.toSeq.sorted))

  // Older reports have no agentName field.
  private def decodeReport(doc: BsonDocument): Report =
    Report(doc.getString("_id").getValue, doc.getString("title").getValue, doc.getString("markdown").getValue,
      doc.getString("asOf").getValue, doc.getString("createdAt").getValue,
      Option(doc.get("agentName")).collect { case name: BsonString => name.getValue })

  def reports(limit: Int, offset: Int, agentName: Option[String]): ZIO[MongoDatabase, Throwable, Seq[Report]] =
    ZIO.serviceWithZIO[MongoDatabase] { db =>
      val collection = db.getCollection[BsonDocument]("reports")
      val query = agentName.fold(collection.find())(name => collection.find(filters.eq("agentName", name)))
      query.sort(Sort.Desc("createdAt"), Sort.Desc("_id")).skip(offset).limit(limit)
        .run.toZIOStream().mapZIO(doc => ZIO.attempt(decodeReport(doc))).runCollect.map(_.toSeq)
    }

  def report(id: String): ZIO[MongoDatabase, Throwable, Option[Report]] =
    ZIO.serviceWithZIO[MongoDatabase](_.getCollection[BsonDocument]("reports").find(filters.eq("_id", id)).runHead
      .flatMap(row => ZIO.foreach(row)(doc => ZIO.attempt(decodeReport(doc)))))

  def insertReport(report: Report): ZIO[MongoDatabase, Throwable, Unit] = {
    val doc = new BsonDocument("_id", new BsonString(report.id))
      .append("title", new BsonString(report.title))
      .append("markdown", new BsonString(report.markdown))
      .append("asOf", new BsonString(report.asOf))
      .append("createdAt", new BsonString(report.createdAt))
    report.agentName.foreach(name => doc.append("agentName", new BsonString(name)))
    ZIO.serviceWithZIO[MongoDatabase](_.getCollection[BsonDocument]("reports").insertOne(doc).unit)
  }

  def ledger: ZIO[MongoDatabase, Throwable, Ledger] = for {
    db <- ZIO.service[MongoDatabase]
    collection = db.getCollection[Ledger]("portfolio")
    _ <- collection.updateOne(filters.eq("_id", "ledger"),
      io.github.zeal18.zio.mongodb.driver.updates.combine(
        io.github.zeal18.zio.mongodb.driver.updates.setOnInsert("revision", 0L),
        io.github.zeal18.zio.mongodb.driver.updates.setOnInsert("json", "[]")),
      io.github.zeal18.zio.mongodb.driver.model.UpdateOptions(upsert = true))
      .catchSome { case e: com.mongodb.MongoException if e.getCode == 11000 => ZIO.unit }
    result <- collection.find(filters.eq("_id", "ledger")).runHead.someOrFail(new IllegalStateException("Missing ledger"))
  } yield result

  def saveLedger(previous: Ledger, json: String): ZIO[MongoDatabase, Throwable, Boolean] =
    ZIO.serviceWithZIO[MongoDatabase](_.getCollection[Ledger]("portfolio")
      .replaceOne(filters.and(filters.eq("_id", previous.id), filters.eq("revision", previous.revision)),
        Ledger(previous.id, previous.revision + 1, json), ReplaceOptions(upsert = false))
      .map(_.getModifiedCount == 1))
}
