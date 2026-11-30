package businesssearch.indexer

import java.sql.DriverManager
import scala.collection.mutable
import scala.util.Using

/** Where the writer gets the current review text of businesses. Serializable: it is used on executors. */
trait ReviewTexts extends Serializable {

  /** business id -> texts of its most recently updated reviews, newest first. Businesses without
    * any review text are left out of the map.
    */
  def load(businessIds: Seq[String]): Map[String, Seq[String]]
}

/** Reads review text from MySQL, the source of truth, at write time. Whatever order review events
  * arrive in, the index ends up with the text as it is now (edits replaced, deleted reviews gone).
  *
  * Only the newest `maxPerBusiness` reviews with text are used, so a business with thousands of
  * reviews does not produce a huge document. Holds only settings; connects on each call.
  */
final class MySqlReviewTexts(url: String, user: String, password: String, maxPerBusiness: Int) extends ReviewTexts {

  def load(businessIds: Seq[String]): Map[String, Seq[String]] =
    if (businessIds.isEmpty) Map.empty
    else {
      val ids = businessIds.distinct
      val sql =
        s"""SELECT business_id, text FROM (
           |  SELECT business_id, text,
           |         ROW_NUMBER() OVER (PARTITION BY business_id ORDER BY updated_at DESC, review_id) AS n
           |  FROM review
           |  WHERE business_id IN (${ids.map(_ => "?").mkString(",")}) AND TRIM(COALESCE(text, '')) <> ''
           |) recent
           |WHERE n <= ?
           |ORDER BY business_id, n""".stripMargin

      Using.Manager { use =>
        val conn = use(DriverManager.getConnection(url, user, password))
        val stmt = use(conn.prepareStatement(sql))
        ids.zipWithIndex.foreach { case (id, i) => stmt.setString(i + 1, id) }
        stmt.setInt(ids.size + 1, maxPerBusiness)
        val rs = use(stmt.executeQuery())
        val texts = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[String]]
        while (rs.next()) texts.getOrElseUpdate(rs.getString(1), mutable.ArrayBuffer.empty) += rs.getString(2)
        texts.map { case (id, ts) => id -> ts.toList }.toMap
      }.get
    }
}
