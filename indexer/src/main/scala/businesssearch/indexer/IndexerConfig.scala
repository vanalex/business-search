package businesssearch.indexer

/** Settings from environment variables, with defaults matching docker-compose.yml (host ports). */
final case class IndexerConfig(
    kafkaBootstrap: String,
    topic: String,
    startingOffsets: String,
    maxOffsetsPerTrigger: Long,
    triggerSeconds: Int,
    openSearchUrl: String,
    index: String,
    bulkSize: Int,
    checkpointDir: String,
    sparkMaster: String
)

object IndexerConfig {
  def fromEnv(env: Map[String, String] = sys.env): IndexerConfig =
    IndexerConfig(
      kafkaBootstrap = env.getOrElse("KAFKA_BOOTSTRAP", "localhost:19092"),
      topic = env.getOrElse("BUSINESS_TOPIC", "yelp.yelp.business"),
      startingOffsets = env.getOrElse("STARTING_OFFSETS", "earliest"),
      maxOffsetsPerTrigger = env.get("MAX_OFFSETS_PER_TRIGGER").flatMap(_.toLongOption).getOrElse(10000L),
      triggerSeconds = env.get("TRIGGER_SECONDS").flatMap(_.toIntOption).getOrElse(2),
      openSearchUrl = env.getOrElse("OPENSEARCH_URL", "http://localhost:9200").stripSuffix("/"),
      index = env.getOrElse("BUSINESS_INDEX", "businesses"),
      bulkSize = env.get("BULK_SIZE").flatMap(_.toIntOption).getOrElse(500),
      checkpointDir = env.getOrElse("CHECKPOINT_DIR", ".checkpoints/business-indexer"),
      sparkMaster = env.getOrElse("SPARK_MASTER", "local[*]")
    )
}
