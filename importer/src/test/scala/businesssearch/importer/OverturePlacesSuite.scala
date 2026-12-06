package businesssearch.importer

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import org.apache.spark.sql.{Row, SparkSession}
import org.apache.spark.sql.types._

import java.nio.{ByteBuffer, ByteOrder}
import scala.jdk.CollectionConverters._

/** Runs the mapping on rows in Overture's schema (the columns it reads), through a real Parquet file. */
class OverturePlacesSuite extends munit.FunSuite {
  private lazy val spark = SparkSession.builder().master("local[1]").config("spark.ui.enabled", "false").getOrCreate()
  override def afterAll(): Unit = spark.stop()

  private val mapper = new ObjectMapper()
  private val sf     = BBox.SanFrancisco

  private val address = StructType(Seq("freeform", "locality", "postcode", "region", "country").map(StructField(_, StringType)))
  private val schema = StructType(Seq(
    StructField("id", StringType),
    StructField("geometry", BinaryType),
    StructField("confidence", DoubleType),
    StructField("addresses", ArrayType(address)),
    StructField("names", StructType(Seq(StructField("primary", StringType)))),
    StructField("operating_status", StringType),
    StructField("taxonomy", StructType(Seq(
      StructField("primary", StringType),
      StructField("hierarchy", ArrayType(StringType)),
      StructField("alternates", ArrayType(StringType))
    ))),
    StructField("bbox", StructType(Seq("xmin", "xmax", "ymin", "ymax").map(StructField(_, DoubleType))))
  ))

  private def wkb(lon: Double, lat: Double): Array[Byte] =
    ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN).put(1.toByte).putInt(1).putDouble(lon).putDouble(lat).array()

  /** A place in Overture's shape; the bbox is the point, rounded like Overture's float32 columns. */
  private def place(
      id: String,
      lon: Double = -122.4075,
      lat: Double = 37.788,
      name: String = "Trattoria Overture",
      confidence: java.lang.Double = 0.9,
      addresses: Seq[Row] = Seq(Row("1 Example St", "San Francisco", "94108-1234", "US-CA", "US")),
      status: String = "open",
      taxonomy: Row = Row("italian_restaurant", Seq("eat_and_drink", "restaurant", "italian_restaurant"), Seq("pizza_restaurant"))
  ): Row = Row(id, wkb(lon, lat), confidence, addresses, Row(name), status, taxonomy,
    Row(lon.toFloat.toDouble, lon.toFloat.toDouble, lat.toFloat.toDouble, lat.toFloat.toDouble))

  /** Items by business id, after a round trip through Parquet. */
  private def items(rows: Row*)(minConfidence: Double = 0.5, bbox: BBox = sf, region: Option[String] = None): Map[String, JsonNode] = {
    val dir = java.nio.file.Files.createTempDirectory("places").resolve("p").toString
    spark.createDataFrame(spark.sparkContext.parallelize(rows), schema).write.parquet(dir)
    OverturePlaces.toItems(spark.read.parquet(dir), bbox, minConfidence, region).collect().map { r =>
      r.getString(0) -> mapper.readTree(r.getString(1))
    }.toMap
  }

  private def strings(n: JsonNode): List[String] = n.elements().asScala.map(_.asText()).toList

  test("maps a place to a batch item the API accepts") {
    val item = items(place("6c1b2f8e-3f0a-4d43-9d3e-5a7c1e2b9f40", lon = -122.40751234567, lat = 37.78812345678))()
      .apply("ovt-6c1b2f8e-3f0a-4d43-9d3e-5a7c1e2b9f40")
    assertEquals(item.path("business_id").asText(), "ovt-6c1b2f8e-3f0a-4d43-9d3e-5a7c1e2b9f40")
    assertEquals(item.path("name").asText(), "Trattoria Overture")
    assertEquals(item.path("address").asText(), "1 Example St")
    assertEquals(item.path("city").asText(), "San Francisco")
    assertEquals(item.path("state").asText(), "CA")
    assertEquals(item.path("postal_code").asText(), "94108-1234")
    // Exact coordinates from the WKB geometry, not the float32 bbox.
    assertEquals(item.path("location").path("lat").asDouble(), 37.78812345678)
    assertEquals(item.path("location").path("lon").asDouble(), -122.40751234567)
    assertEquals(strings(item.path("categories")), List("Eat And Drink", "Restaurant", "Italian Restaurant", "Pizza Restaurant"))
    assertEquals(item.path("is_open").asBoolean(), true)
    assertEquals(item.path("source").asText(), "overture")
    assertEquals(item.path("source_id").asText(), "6c1b2f8e-3f0a-4d43-9d3e-5a7c1e2b9f40")
    assert(!item.has("stars") && !item.has("review_count"), "stars and review_count are read-only in the API")
  }

  test("drops places outside the bbox, below the confidence threshold, or without a name or point") {
    val got = items(
      place("in"),
      place("outside", lon = -122.2711, lat = 37.8044), // Oakland
      place("low-confidence", confidence = 0.2),
      place("no-confidence", confidence = null),
      place("no-name", name = null),
      place("blank-name", name = "   "),
      place("long-name", name = "x" * 256),
      Row("no-geometry", null, 0.9, Seq.empty[Row], Row("Nowhere"), "open", null, Row(-122.4, -122.4, 37.78, 37.78))
    )()
    assertEquals(got.keySet, Set("ovt-in"))
  }

  test("closed places are imported as not open; unknown status counts as open") {
    val got = items(place("perm", status = "permanently_closed"), place("temp", status = "temporarily_closed"), place("unknown", status = null))()
    assertEquals(got.view.mapValues(_.path("is_open").asBoolean()).toMap, Map("ovt-perm" -> false, "ovt-temp" -> false, "ovt-unknown" -> true))
  }

  test("missing or over-long optional values become absent instead of rejecting the place") {
    val got = items(
      place("no-address", addresses = null, taxonomy = null),
      place("long", addresses = Seq(Row("a" * 256, "c" * 101, "p" * 21, "Region-Too-Long", "US"))),
      place("primary-only", taxonomy = Row("coffee_shop", null, null))
    )()
    val none = got("ovt-no-address")
    assert(!none.has("address") && !none.has("city") && !none.has("state") && !none.has("postal_code"), none.toString)
    assertEquals(strings(none.path("categories")), Nil)
    val long = got("ovt-long")
    assert(!long.has("address") && !long.has("city") && !long.has("postal_code") && !long.has("state"), long.toString)
    assertEquals(strings(got("ovt-primary-only").path("categories")), List("Coffee Shop"))
  }

  test("the region filter keeps places in the region and places with no region, and drops the rest") {
    val berlin = BBox.Berlin
    def at(id: String, region: String) =
      place(id, lon = 13.40, lat = 52.52, addresses = Seq(Row("Unter den Linden 1", "Berlin", "10117", region, "DE")))
    val rows = Seq(at("be", "DE-BE"), at("bb", "DE-BB"), at("lower", "de-be"), at("none", null), at("blank", " "),
      place("no-address", lon = 13.40, lat = 52.52, addresses = null))
    for (wanted <- Seq("BE", "DE-BE", "be")) {
      val got = items(rows: _*)(bbox = berlin, region = Some(wanted))
      assertEquals(got.keySet, Set("ovt-be", "ovt-lower", "ovt-none", "ovt-blank", "ovt-no-address"), wanted)
      assertEquals(got("ovt-be").path("state").asText(), "BE")
    }
    assertEquals(items(rows: _*)(bbox = berlin).size, rows.size)
  }
}
