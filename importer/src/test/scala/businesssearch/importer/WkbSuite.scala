package businesssearch.importer

import java.nio.{ByteBuffer, ByteOrder}
import java.util.Base64

class WkbSuite extends munit.FunSuite {
  private def point(order: ByteOrder, tpe: Int, x: Double, y: Double): Array[Byte] = {
    val b = ByteBuffer.allocate(21).order(order)
    b.put(if (order == ByteOrder.LITTLE_ENDIAN) 1.toByte else 0.toByte).putInt(tpe).putDouble(x).putDouble(y)
    b.array()
  }

  test("reads a real Overture geometry exactly") {
    // Winter Park at Civic Center, release 2026-11-18.0. Its float32 bbox is
    // x -122.41780090..-122.41778564, y 37.78023529..37.78024292: the exact point lies inside it.
    val (lon, lat) = Wkb.point(Base64.getDecoder.decode("AQEAAAAWs284vZpewEZ97fTe40JA")).get
    assertEquals((lon, lat), (-122.4177991, 37.7802416))
    assert(lon >= -122.41780090 && lon <= -122.41778564 && lat >= 37.78023529 && lat <= 37.78024292)
  }

  test("reads little- and big-endian points") {
    assertEquals(Wkb.point(point(ByteOrder.LITTLE_ENDIAN, 1, -122.4075, 37.788)), Some((-122.4075, 37.788)))
    assertEquals(Wkb.point(point(ByteOrder.BIG_ENDIAN, 1, 179.99, -89.5)), Some((179.99, -89.5)))
  }

  test("anything but a 2D point is None") {
    assertEquals(Wkb.point(null), None)
    assertEquals(Wkb.point(Array[Byte](1, 1, 0)), None)
    assertEquals(Wkb.point(point(ByteOrder.LITTLE_ENDIAN, 3, 1, 2)), None)          // polygon type
    assertEquals(Wkb.point(point(ByteOrder.LITTLE_ENDIAN, 1001, 1, 2)), None)       // Point Z
    assertEquals(Wkb.point(point(ByteOrder.LITTLE_ENDIAN, 1, Double.NaN, Double.NaN)), None) // empty point
    val badOrder = point(ByteOrder.LITTLE_ENDIAN, 1, 1, 2); badOrder(0) = 7
    assertEquals(Wkb.point(badOrder), None)
  }
}
