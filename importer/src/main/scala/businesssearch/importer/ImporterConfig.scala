package businesssearch.importer

/** An area as west, south, east, north in degrees (`IMPORT_BBOX=w,s,e,n`). */
final case class BBox(west: Double, south: Double, east: Double, north: Double) {
  require(west < east && south < north, s"bbox must be west,south,east,north with west < east and south < north: $this")
  def contains(lat: Double, lon: Double): Boolean = lat >= south && lat <= north && lon >= west && lon <= east
}

object BBox {
  /** The state of Berlin. The rectangle also covers parts of Brandenburg (Potsdam, ...): see [[ImporterConfig.region]]. */
  val Berlin: BBox = BBox(13.0884, 52.3383, 13.7612, 52.6755)

  /** The city of San Francisco (mainland), the area the demo data and the search tests use. */
  val SanFrancisco: BBox = BBox(-122.5149, 37.7081, -122.3570, 37.8324)

  def parse(s: String): BBox = s.split(',').map(_.trim.toDouble) match {
    case Array(w, so, e, n) => BBox(w, so, e, n)
    case _                  => throw new IllegalArgumentException(s"IMPORT_BBOX must be west,south,east,north, got '$s'")
  }
}

final case class ImporterConfig(
    sparkMaster: String,
    placesPath: Option[String], // IMPORT_PLACES_PATH: read these files instead of the Overture bucket (tests, local copies)
    release: Option[String],    // IMPORT_RELEASE, e.g. 2026-11-18.0; None = the latest release in the bucket
    bbox: BBox,
    region: Option[String],     // IMPORT_REGION: keep only places in this region, e.g. BE (or DE-BE); see fromEnv
    minConfidence: Double,
    limit: Option[Int],
    output: Option[String],     // IMPORT_OUTPUT: write JSON lines to this file instead of calling the API (dry run)
    apiUrl: String,
    batchSize: Int
)

object ImporterConfig {
  val Bucket = "s3a://overturemaps-us-west-2/release"

  def fromEnv(env: Map[String, String] = sys.env): ImporterConfig = {
    def opt(name: String) = env.get(name).map(_.trim).filter(_.nonEmpty)
    val batchSize = opt("IMPORT_BATCH_SIZE").fold(500)(_.toInt)
    // Without IMPORT_BBOX the import is Berlin, the state only (BE). With a BBOX of your own there is
    // no region filter unless IMPORT_REGION is given. IMPORT_REGION=none turns it off.
    val bbox   = opt("IMPORT_BBOX").map(BBox.parse)
    val region = opt("IMPORT_REGION") match {
      case Some(r) if r.equalsIgnoreCase("none") => None
      case Some(r)                               => Some(r)
      case None                                  => if (bbox.isEmpty) Some("BE") else None
    }
    require(batchSize >= 1 && batchSize <= 500, "IMPORT_BATCH_SIZE must be 1-500 (the batch API's limit)")
    ImporterConfig(
      sparkMaster = opt("SPARK_MASTER").getOrElse("local[*]"),
      placesPath = opt("IMPORT_PLACES_PATH"),
      release = opt("IMPORT_RELEASE"),
      bbox = bbox.getOrElse(BBox.Berlin),
      region = region,
      minConfidence = opt("IMPORT_MIN_CONFIDENCE").fold(0.5)(_.toDouble),
      limit = opt("IMPORT_LIMIT").map(_.toInt),
      output = opt("IMPORT_OUTPUT"),
      apiUrl = opt("API_URL").getOrElse("http://localhost:8090").stripSuffix("/"),
      batchSize = batchSize
    )
  }
}
