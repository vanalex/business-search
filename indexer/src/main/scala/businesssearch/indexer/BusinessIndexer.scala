package businesssearch.indexer

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.streaming.Trigger
import org.slf4j.LoggerFactory

/** Streams `yelp.yelp.business` change events from Redpanda into the OpenSearch `businesses` index.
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

    val writer = new OpenSearchBulkWriter(config.openSearchUrl, config.index, config.bulkSize)

    val changes = spark.readStream
      .format("kafka")
      .option("kafka.bootstrap.servers", config.kafkaBootstrap)
      .option("subscribe", config.topic)
      .option("startingOffsets", config.startingOffsets)
      .option("maxOffsetsPerTrigger", config.maxOffsetsPerTrigger)
      .load()

    val indexBatch: (DataFrame, Long) => Unit = (batch, batchId) => {
      val writePartition: Iterator[Row] => Iterator[(Long, Long)] = rows => Iterator(writer.write(rows))
      val counts = BusinessEvents.latestActions(batch).rdd.mapPartitions(writePartition).collect()
      val (indexed, deleted) = counts.foldLeft((0L, 0L)) { case ((i, d), (pi, pd)) => (i + pi, d + pd) }
      if (indexed + deleted > 0)
        log.info(s"batch $batchId: indexed $indexed, deleted $deleted business(es) in '${config.index}'")
    }

    val query = changes.writeStream
      .queryName("business-indexer")
      .foreachBatch(indexBatch)
      .option("checkpointLocation", config.checkpointDir)
      .trigger(Trigger.ProcessingTime(s"${config.triggerSeconds} seconds"))
      .start()

    log.info(
      s"business-indexer started: ${config.kafkaBootstrap}/${config.topic} -> ${config.openSearchUrl}/${config.index} " +
        s"(checkpoint ${config.checkpointDir})"
    )
    query.awaitTermination()
  }
}
