package businesssearch.indexer

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.streaming.Trigger
import org.slf4j.LoggerFactory

/** Streams `yelp.yelp.business` and `yelp.yelp.review` change events from Redpanda into the
  * OpenSearch `businesses` index. Review text is read from MySQL when a document is written.
  *
  * Delivery is at-least-once: Spark commits Kafka offsets to the checkpoint only after a micro-batch
  * has been written, and replays are harmless because documents are keyed by business id.
  * Delete the checkpoint directory to re-index everything from the start of the topic.
  */
object BusinessIndexer {
  private val log = LoggerFactory.getLogger(getClass)

  def main(args: Array[String]): Unit = {
    val config = IndexerConfig.fromEnv()

    val builder = SparkSession
      .builder()
      .appName("business-indexer")
      // Micro-batches are small; the default 200 shuffle partitions would only add overhead.
      .config("spark.sql.shuffle.partitions", "4")
    // spark-submit sets the master; when run from sbt, use local mode.
    if (!sys.props.contains("spark.master")) builder.master(config.sparkMaster)
    val spark = builder.getOrCreate()

    val reviewTexts = new MySqlReviewTexts(config.dbUrl, config.dbUser, config.dbPassword, config.maxReviewsPerBusiness)
    val writer      = new OpenSearchBulkWriter(config.openSearchUrl, config.index, config.bulkSize, reviewTexts)

    val changes = spark.readStream
      .format("kafka")
      .option("kafka.bootstrap.servers", config.kafkaBootstrap)
      .option("subscribe", s"${config.topic},${config.reviewTopic}")
      .option("startingOffsets", config.startingOffsets)
      .option("maxOffsetsPerTrigger", config.maxOffsetsPerTrigger)
      .load()

    val indexBatch: (DataFrame, Long) => Unit = (batch, batchId) => {
      val writePartition: Iterator[Row] => Iterator[OpenSearchBulkWriter.Counts] = rows => Iterator(writer.write(rows))
      val c = BusinessEvents
        .latestActions(batch, config.reviewTopic)
        .rdd
        .mapPartitions(writePartition)
        .collect()
        .foldLeft(OpenSearchBulkWriter.Counts.Zero)(_ + _)
      if (c.indexed + c.deleted + c.refreshed > 0)
        log.info(
          s"batch $batchId: indexed ${c.indexed}, deleted ${c.deleted}, refreshed reviews of ${c.refreshed} business(es) in '${config.index}'"
        )
    }

    val query = changes.writeStream
      .queryName("business-indexer")
      .foreachBatch(indexBatch)
      .option("checkpointLocation", config.checkpointDir)
      .trigger(Trigger.ProcessingTime(s"${config.triggerSeconds} seconds"))
      .start()

    log.info(
      s"business-indexer started: ${config.kafkaBootstrap}/${config.topic},${config.reviewTopic} -> ${config.openSearchUrl}/${config.index} " +
        s"(checkpoint ${config.checkpointDir})"
    )
    query.awaitTermination()
  }
}
