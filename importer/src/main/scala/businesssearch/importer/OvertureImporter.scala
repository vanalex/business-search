package businesssearch.importer

import org.apache.hadoop.fs.Path
import org.apache.spark.sql.SparkSession
import org.slf4j.LoggerFactory

import java.io.PrintWriter
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import scala.util.Using

/** Imports one area of Overture Places into MySQL through the batch API, so validation, CDC and
  * indexing work as for any other write. Re-running updates the same rows: ids are `ovt-<overture id>`.
  * Places that drop out of Overture are not deleted.
  */
object OvertureImporter {
  private val log = LoggerFactory.getLogger(getClass)

  def main(args: Array[String]): Unit = {
    val config = ImporterConfig.fromEnv()

    // Before Spark starts and reads Overture, which takes a minute: fail at once if the API is down.
    val client = config.output match {
      case Some(_) => None // dry run: the API is not called
      case None =>
        val c = new BatchClient(config.apiUrl)
        try c.checkReachable()
        catch {
          case e: BatchClient.ApiUnavailable =>
            log.error(e.getMessage)
            sys.exit(1)
        }
        log.info(s"API at ${config.apiUrl} is reachable")
        Some(c)
    }

    val builder = SparkSession
      .builder()
      .appName("overture-importer")
      // The Overture bucket is public: no credentials.
      .config("spark.hadoop.fs.s3a.aws.credentials.provider", "org.apache.hadoop.fs.s3a.AnonymousAWSCredentialsProvider")
      .config("spark.hadoop.fs.s3a.endpoint.region", "us-west-2")
    if (!sys.props.contains("spark.master")) builder.master(config.sparkMaster)
    val spark = builder.getOrCreate()

    try {
      val path = config.placesPath.getOrElse {
        val release = config.release.getOrElse(latestRelease(spark))
        s"${ImporterConfig.Bucket}/$release/theme=places/type=place/"
      }
      log.info(s"reading $path, bbox ${config.bbox}, region ${config.region.getOrElse("any")}, confidence >= ${config.minConfidence}")

      val all   = OverturePlaces.toItems(spark.read.parquet(path), config.bbox, config.minConfidence, config.region)
      val items = config.limit.fold(all)(all.limit)
      val json  = items.select("json").toLocalIterator()

      val started = System.nanoTime()
      config.output match {
        case Some(file) =>
          Files.createDirectories(Paths.get(file).toAbsolutePath.getParent)
          var n = 0
          Using.resource(new PrintWriter(Files.newBufferedWriter(Paths.get(file), StandardCharsets.UTF_8))) { out =>
            while (json.hasNext) { out.println(json.next().getString(0)); n += 1 }
          }
          log.info(s"wrote $n items to $file in ${seconds(started)} s (dry run: the API was not called)")

        case None =>
          val api   = client.get
          var total  = BatchClient.Counts.Zero
          val batch  = scala.collection.mutable.ArrayBuffer.empty[String]
          def flush(): Unit = if (batch.nonEmpty) {
            total = total + api.send(batch.toSeq)
            batch.clear()
            if (total.total % (config.batchSize * 20) == 0) log.info(s"${total.total} items sent: $total")
          }
          while (json.hasNext) {
            batch += json.next().getString(0)
            if (batch.size == config.batchSize) flush()
          }
          flush()
          log.info(s"done in ${seconds(started)} s: ${total.total} items, $total")
      }
    } finally spark.stop()
  }

  /** The newest `release/<yyyy-mm-dd.n>/` in the bucket (names sort by date). */
  private def latestRelease(spark: SparkSession): String = {
    val root = new Path(ImporterConfig.Bucket + "/")
    val fs   = root.getFileSystem(spark.sparkContext.hadoopConfiguration)
    val releases = fs.listStatus(root).filter(_.isDirectory).map(_.getPath.getName).filter(_.matches("""\d{4}-\d{2}-\d{2}\.\d+"""))
    if (releases.isEmpty) throw new IllegalStateException(s"no releases found under ${URI.create(root.toString)}")
    releases.max
  }

  private def seconds(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1000000000L
}
