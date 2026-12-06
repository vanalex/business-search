# business-search

Find local businesses by what they do and where they are.

`business-search` is a backend service that lets people search a catalogue of businesses
(restaurants, cafés, shops…) with free text — *"pasta"*, *"coffee tea"* — and narrow the results
by location, category, and whether the place is open. Results are ranked to surface what a
user most likely wants: relevant to the query, well rated, and close by.

## What it does

- **Search** — `GET /v1/search` combines:
  - **Full-text query** (`q`) over business names, categories, addresses and review text
    (with name matches weighted highest).
  - **Near me** (`lat`, `lon`, `radius` like `500m` or `2km`) — only businesses within the
    radius, each result with its distance.
  - **Filters** — one or more `category` values and `open=true|false`.
  - **Order** — `sort=relevance` (default) or `sort=distance` for nearest first (needs a location).
  - **Paging** (`page`, `size`).
- **Business details** — `GET /v1/businesses/{id}` returns one business (address, location,
  categories, rating, review count), straight from the source of truth, or a 404.
- **Ranking** — text relevance, boosted by star rating and, when a location is given, by
  proximity (closer is better, with a smooth falloff across the radius).
- **Keeping the catalogue up to date** — clients add or change businesses through the API
  (`PUT /v1/businesses/{id}`, or `POST /v1/businesses/batch` for many at once). Changes become
  searchable within seconds, with no manual reindexing. Ratings and review counts are derived
  from reviews and can't be set by clients.
- **Clear errors** — invalid requests get a 400 explaining which parameter is wrong and why;
  a slow or unavailable search backend gets its own status instead of a generic failure.

### How it works

```
API (PUT/POST) ──► MySQL ──► Debezium ──► Redpanda ──► Spark indexer ──► OpenSearch ◄── API (GET /v1/search)
```

MySQL is the source of truth. Every change is captured from its binlog by Debezium,
streamed through Redpanda (Kafka), and written into OpenSearch by a Spark Structured
Streaming job (`indexer/`). Searches are served from OpenSearch.

## Running it locally

Requirements: Docker, sbt, JDK 21 (for the Spark indexer; set `SPARK_JAVA_HOME` if it isn't
your default), and `curl` + `jq` for the Makefile helpers.

```sh
# 1. Infrastructure: MySQL, Redpanda, Debezium, OpenSearch (+ consoles)
docker compose up -d

# 2. The API, on http://localhost:8090
sbt run

# 3. The indexer, in another terminal (keeps OpenSearch in sync with MySQL)
sbt indexer/run

# 4. Load sample data and try it
make seed
make search Q=pasta
make near Q=coffee DIST=500m
```

Or call the API directly:

```sh
curl 'http://localhost:8090/v1/search?q=coffee&lat=37.788&lon=-122.4075&radius=1km&open=true'
```

Run `make help` for all helper targets (`put`, `gen`, `doc`, `category`, …).
Useful UIs: Redpanda Console at http://localhost:8080, OpenSearch Dashboards at http://localhost:5601.

Configuration is read from environment variables (`HTTP_PORT`, `DB_URL`, `OPENSEARCH_URL`, …);
the defaults match `docker-compose.yml`.

### Real data: Overture Places

`importer/` is a Spark batch job that reads one area of [Overture Places](https://docs.overturemaps.org/guides/places/)
straight from its public S3 bucket (GeoParquet, no credentials) and writes it through
`POST /v1/businesses/batch`, so CDC and the indexer make it searchable like any other write.

```sh
make import-dry                      # Berlin -> target/overture/items.jsonl, API not called
make import                          # Berlin -> the API (must be running)
make import BBOX=-122.5149,37.7081,-122.357,37.8324              # San Francisco (~68k places)
make import BBOX=9.73,53.39,10.33,53.74 REGION=HH MIN_CONFIDENCE=0.7   # Hamburg, the city state only
```

- The default area is the state of Berlin: its bounding box, plus `REGION=BE`, because the box also
  covers parts of Brandenburg (Potsdam, …). The region filter drops places whose region is another one
  and keeps places with no region (about a quarter have none), so a few Brandenburg places without a
  region still come in. `REGION=none` turns the filter off.

- Before reading Overture, `make import` checks that the API answers (a lookup of a business that does not
  exist must give 404) and stops at once with a clear message if it doesn't. `import-dry` skips the check.
- Ids are `ovt-<overture id>` with `source = overture`, so re-running updates the same rows.
  Places that disappear from Overture are not deleted.
- Location comes from the WKB `geometry` (the `bbox` columns are float32, about 1 m off).
- Categories are Overture's taxonomy made readable (`italian_restaurant` → `Italian Restaurant`),
  with the hierarchy above it (`Eat And Drink`, `Restaurant`) and the alternates.
- `operating_status` other than `open` imports as `is_open = false`. Overture has no ratings: `stars` stays null.
- Settings: `IMPORT_BBOX` (`west,south,east,north`; default Berlin), `IMPORT_REGION` (`BE` or `DE-BE`; default
  `BE` with the default area, none with your own `IMPORT_BBOX`), `IMPORT_RELEASE` (default: the latest),
  `IMPORT_MIN_CONFIDENCE` (default 0.5), `IMPORT_LIMIT`, `IMPORT_OUTPUT` (dry run to a file), `API_URL`.

### Tests

```sh
sbt test            # unit tests
sbt it/test         # integration tests against real MySQL/OpenSearch (needs Docker)
sbt indexer/test    # indexer tests
sbt importer/test   # Overture importer tests
```
