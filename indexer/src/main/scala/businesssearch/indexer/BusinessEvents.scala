package businesssearch.indexer

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.functions._
import org.apache.spark.sql.types._

/** Turns Debezium change events for `yelp.business` and `yelp.review` into OpenSearch actions.
  *
  * Event format (JSON converter without schemas, decimal.handling.mode=string):
  * {{{
  *   key:   {"business_id": "b-0001"}
  *   value: {"before": {...} | null, "after": {...} | null, "op": "c" | "u" | "d" | "r", ...}
  *          or null (tombstone after a delete)
  * }}}
  */
object BusinessEvents {

  /** Columns of the `business` table as Debezium writes them. */
  val rowSchema: StructType = StructType(
    Seq(
      StructField("business_id", StringType),
      StructField("name", StringType),
      StructField("address", StringType),
      StructField("city", StringType),
      StructField("state", StringType),
      StructField("postal_code", StringType),
      StructField("latitude", DoubleType),
      StructField("longitude", DoubleType),
      StructField("stars", StringType),       // DECIMAL(2,1) as a string, e.g. "4.5"
      StructField("review_count", IntegerType),
      StructField("is_open", IntegerType),    // BOOLEAN is TINYINT(1): 0 / 1
      StructField("categories", StringType),  // "Restaurants, Italian"
      StructField("updated_at", StringType)   // ISO-8601 UTC, e.g. "2026-11-28T19:57:03.569Z"
    )
  )

  val eventSchema: StructType = StructType(
    Seq(
      StructField("before", rowSchema),
      StructField("after", rowSchema),
      StructField("op", StringType),
      StructField("ts_ms", LongType)
    )
  )

  /** Index the business document (from the event), with its review text. */
  val Index = "index"

  /** Remove the business document. */
  val Delete = "delete"

  /** Only the business's reviews changed: replace the document's review text, keep the rest. */
  val Reviews = "reviews"

  /** Kafka rows (`topic`, `value`, `offset`) -> one row per business: `business_id`, `action`, `document`.
    *
    * Business events: only the latest one of each business in the batch is kept, so a create
    * followed by a delete in the same micro-batch ends as a delete. Debezium keys events by primary
    * key, so all events of one business are in the same partition and the offset orders them.
    *
    * Review events (rows of `reviewTopic`; review rows also carry `business_id`, so the same schema
    * reads it) become a `reviews` action for their business, unless the batch also has a business
    * event for it: `index` writes the review text anyway, and after a `delete` there is nothing to update.
    *
    * `document` is the OpenSearch JSON for `index` actions and null otherwise.
    */
  def latestActions(kafka: DataFrame, reviewTopic: String): DataFrame = {
    val isReview = col("topic") === reviewTopic
    val events = kafka
      .where(col("value").isNotNull) // tombstones carry nothing new: the "d" event before them did the work
      .select(col("topic"), col("offset"), from_json(col("value").cast(StringType), eventSchema).as("e"))
      .where(col("e.op").isin("c", "u", "r", "d"))
      .select(
        coalesce(col("e.after.business_id"), col("e.before.business_id")).as("business_id"),
        // Business events outrank review events; among business events the latest offset wins.
        struct((!isReview).as("is_business"), col("offset")).as("rank"),
        when(isReview, lit(Reviews)).when(col("e.op") === "d", lit(Delete)).otherwise(lit(Index)).as("action"),
        when(!isReview && col("e.op") =!= "d", to_json(document(col("e.after")))).as("document")
      )
      .where(col("business_id").isNotNull)

    events
      .groupBy(col("business_id"))
      .agg(max_by(struct(col("action"), col("document")), col("rank")).as("latest"))
      .select(col("business_id"), col("latest.action").as("action"), col("latest.document").as("document"))
  }

  /** The indexed document, without `review_text` (the writer adds it). Shape must match
    * docker/opensearch/business-template.json (dynamic: strict). Null fields are left out of the JSON.
    */
  private def document(row: Column): Column =
    struct(
      row("business_id").as("business_id"),
      row("name").as("name"),
      row("address").as("address"),
      row("city").as("city"),
      row("state").as("state"),
      row("postal_code").as("postal_code"),
      struct(row("latitude").as("lat"), row("longitude").as("lon")).as("location"),
      filter(transform(split(row("categories"), ","), c => trim(c)), c => length(c) > 0).as("categories"),
      row("stars").cast(FloatType).as("stars"),
      row("review_count").as("review_count"),
      (row("is_open") =!= 0).as("is_open"),
      row("updated_at").as("updated_at")
    )
}
