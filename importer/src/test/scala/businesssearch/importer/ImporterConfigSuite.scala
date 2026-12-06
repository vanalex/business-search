package businesssearch.importer

class ImporterConfigSuite extends munit.FunSuite {
  test("by default the import is the state of Berlin") {
    val c = ImporterConfig.fromEnv(Map.empty)
    assertEquals(c.bbox, BBox.Berlin)
    assertEquals(c.region, Some("BE"))
    assertEquals(c.minConfidence, 0.5)
    assertEquals(c.release, None)
  }

  test("a bbox of your own has no region filter unless one is given") {
    val sf = ImporterConfig.fromEnv(Map("IMPORT_BBOX" -> "-122.5149,37.7081,-122.357,37.8324"))
    assertEquals((sf.bbox, sf.region), (BBox.SanFrancisco, None))
    val sfCa = ImporterConfig.fromEnv(Map("IMPORT_BBOX" -> "-122.5149,37.7081,-122.357,37.8324", "IMPORT_REGION" -> "CA"))
    assertEquals(sfCa.region, Some("CA"))
  }

  test("IMPORT_REGION=none turns the filter off; empty values mean the defaults (as make passes them)") {
    assertEquals(ImporterConfig.fromEnv(Map("IMPORT_REGION" -> "none")).region, None)
    val c = ImporterConfig.fromEnv(Map("IMPORT_BBOX" -> "", "IMPORT_REGION" -> " ", "IMPORT_MIN_CONFIDENCE" -> ""))
    assertEquals((c.bbox, c.region, c.minConfidence), (BBox.Berlin, Some("BE"), 0.5))
  }

  test("a malformed bbox is an error") {
    intercept[IllegalArgumentException](ImporterConfig.fromEnv(Map("IMPORT_BBOX" -> "1,2,3")))
    intercept[IllegalArgumentException](ImporterConfig.fromEnv(Map("IMPORT_BBOX" -> "13.7,52.3,13.0,52.6"))) // west > east
  }
}
