package businesssearch.importer

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.expressions.UserDefinedFunction
import org.apache.spark.sql.functions._

/** Overture Places rows -> items for `POST /v1/businesses/batch`.
  *
  * Column limits mirror the API's validation, so an over-long optional value becomes null instead of
  * getting the whole place rejected. Overture has no ratings or reviews: stars stay null.
  */
object OverturePlaces {
  val Source   = "overture"
  val IdPrefix = "ovt-"

  final case class Point(lat: Double, lon: Double)

  private val pointOf: UserDefinedFunction = udf { (geometry: Array[Byte]) =>
    Wkb.point(geometry).map { case (lon, lat) => Point(lat, lon) }
  }

  /** Items as two columns: `business_id`, and `json`, the item as the batch API takes it.
    *
    * @param region keep only places in this region (`BE` or `DE-BE`). Places whose region is unknown are
    *               kept: about a quarter of them have none, and the bbox already bounds them.
    */
  def toItems(places: DataFrame, bbox: BBox, minConfidence: Double, region: Option[String] = None): DataFrame = {
    val address = col("addresses").getItem(0)
    val state   = regexp_replace(trim(address.getField("region")), "^[A-Za-z]{2}-", "") // "US-CA" -> "CA"
    val inRegion = region.fold(lit(true)) { r =>
      val wanted = r.trim.replaceFirst("^[A-Za-z]{2}-", "")
      state.isNull || state === "" || upper(state) === wanted.toUpperCase
    }
    // Overture categories are slugs ("italian_restaurant"); the API stores display names ("Italian Restaurant").
    val slugs = coalesce(
      col("taxonomy.hierarchy"),
      when(col("taxonomy.primary").isNotNull, array(col("taxonomy.primary")))
    )
    val categories = slice(
      filter(
        array_distinct(transform(concat(coalesce(slugs, emptyStrings), coalesce(col("taxonomy.alternates"), emptyStrings)), humanize(_))),
        c => length(c) > 0 && length(c) <= 100 && !c.contains(",")
      ),
      1,
      50
    )

    places
      // Coarse filter on the bbox columns first: Parquet skips row groups outside the area.
      .where(
        col("bbox.xmin") <= bbox.east && col("bbox.xmax") >= bbox.west &&
          col("bbox.ymin") <= bbox.north && col("bbox.ymax") >= bbox.south
      )
      .where(coalesce(col("confidence"), lit(0.0)) >= minConfidence)
      .where(inRegion)
      .withColumn("point", pointOf(col("geometry")))
      .withColumn("name", trim(col("names.primary")))
      .where(col("point").isNotNull && col("name").isNotNull && length(col("name")).between(1, 255))
      .where(
        col("point.lat").between(bbox.south, bbox.north) && col("point.lon").between(bbox.west, bbox.east)
      )
      .select(
        concat(lit(IdPrefix), col("id")).as("business_id"),
        to_json(
          struct(
            concat(lit(IdPrefix), col("id")).as("business_id"),
            col("name"),
            upTo(address.getField("freeform"), 255).as("address"),
            upTo(address.getField("locality"), 100).as("city"),
            upTo(state, 10).as("state"),
            upTo(address.getField("postcode"), 20).as("postal_code"),
            struct(col("point.lat").as("lat"), col("point.lon").as("lon")).as("location"),
            categories.as("categories"),
            // open, temporarily_closed, permanently_closed; unknown counts as open.
            coalesce(col("operating_status") === "open", lit(true)).as("is_open"),
            lit(Source).as("source"),
            col("id").as("source_id")
          )
        ).as("json")
      )
  }

  private def emptyStrings: Column = array().cast("array<string>")

  /** "italian_restaurant" -> "Italian Restaurant". */
  private def humanize(slug: Column): Column = initcap(trim(regexp_replace(slug, "_", " ")))

  /** The trimmed value, or null when blank or longer than `max` characters. */
  private def upTo(c: Column, max: Int): Column = {
    val t = trim(c)
    when(length(t).between(1, max), t)
  }
}
