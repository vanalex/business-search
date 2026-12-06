package businesssearch.importer

import java.nio.{ByteBuffer, ByteOrder}

/** Reads the coordinates of a WKB point. Overture's `bbox` columns are float32 (about 1 m off), so the
  * exact location comes from the `geometry` column instead.
  */
object Wkb {
  private val PointType = 1

  /** (lon, lat) of a 2D WKB Point, or None for anything else (other geometry types, EWKB flags, bad input). */
  def point(bytes: Array[Byte]): Option[(Double, Double)] =
    if (bytes == null || bytes.length < 21) None
    else {
      val order = bytes(0) match {
        case 0 => Some(ByteOrder.BIG_ENDIAN)
        case 1 => Some(ByteOrder.LITTLE_ENDIAN)
        case _ => None
      }
      order.flatMap { o =>
        val buf = ByteBuffer.wrap(bytes).order(o)
        if (buf.getInt(1) != PointType) None
        else {
          val (x, y) = (buf.getDouble(5), buf.getDouble(13))
          if (x.isNaN || y.isNaN) None else Some((x, y)) // NaN coordinates are WKB's empty point
        }
      }
    }
}
