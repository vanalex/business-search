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

## Architecture

![Architecture: clients and the Overture importer write through the API into MySQL; Debezium streams binlog changes through Redpanda to a Spark indexer that writes OpenSearch; searches read OpenSearch, details read MySQL](docs/architecture.png)

The design separates writing from searching. **MySQL is the source of truth**: every write
lands there first, in a transaction. **OpenSearch is a read model** built from MySQL's change
stream, used only for search. It can be thrown away and rebuilt from MySQL at any time.
Nothing writes to OpenSearch except the indexer.

The numbers match the diagram:

1. **A client writes.** `PUT /v1/businesses/{id}` or `POST /v1/businesses/batch` (up to 500)
   upserts businesses, and `PUT`/`DELETE /v1/businesses/{id}/review` writes reviews. The API
   validates the request and answers with problem+json errors when it is wrong. The Overture
   importer (`importer/`, a Spark batch job reading GeoParquet from S3) is just another client
   of the batch endpoint, so imported places get the same validation and indexing.
2. **MySQL stores it.** Businesses are upserted (the response says `created`, `updated` or
   `unchanged`). A review write locks the business row and recalculates its `stars` and
   `review_count` in the same transaction, so ratings never disagree with the reviews.
3. **Debezium captures the change.** It reads MySQL's binlog (row format, GTID) and publishes
   one JSON event per changed row to the Redpanda topics `yelp.yelp.business` and
   `yelp.yelp.review`, keyed by `business_id`. All events of one business are therefore in
   order in the same partition. The API never publishes events itself, so a write can't reach
   MySQL and be missed by the index.
4. **The indexer consumes the events.** `indexer/` is a Spark Structured Streaming job that
   reads a micro-batch every 2 seconds and keeps only the latest event per business. For each
   business it is about to index, it reads the newest 100 review texts from MySQL, so the
   document always has the current reviews, whatever order the events came in.
5. **OpenSearch is updated.** The indexer sends `_bulk` index, delete or partial-update
   requests to the `businesses` index, using the business id as the document id. Spark
   records its progress (Kafka offsets) in a checkpoint only after OpenSearch has accepted a
   batch. After a crash it replays from the checkpoint, which is harmless because a document
   written twice ends up the same.
6. **A client searches.** `GET /v1/search` turns the parameters into a `function_score`
   query: text relevance (name, categories, address, review text) multiplied by a rating
   factor and, with a location, a distance decay. Radius, category and open/closed are filters.
   `GET /v1/businesses/{id}` and the review reads go straight to MySQL instead.

What follows from this design:

- **Search is eventually consistent.** A write shows up in search a few seconds later (CDC plus
  the indexer's 2-second trigger). Detail reads come from MySQL, so they show a write at once.
- **Writes don't depend on search.** If OpenSearch or the indexer is down, writes still succeed
  and the index catches up from Redpanda when the indexer is back. If OpenSearch is down,
  search answers 503, or 504 when it is too slow.
- **One write path.** Clients and importers go through the same API and the same CDC pipeline,
  so there is no second way for data to enter the index.

| Component | Role | Code / config |
|---|---|---|
| API | HTTP API: validation, writes to MySQL, search queries to OpenSearch | `src/` (Scala 3, http4s, doobie) |
| MySQL 8.4 | Source of truth: `business`, `review` | `docker/mysql/` |
| Debezium | Change data capture from the binlog | `docker/debezium/mysql-connector.json` |
| Redpanda | Kafka-compatible broker for the change events | `docker-compose.yml` |
| Indexer | Change events → OpenSearch documents | `indexer/` (Scala 2.13, Spark) |
| OpenSearch | Search index (`businesses`, strict mapping) | `docker/opensearch/business-template.json` |
| Importer | Overture Places → batch API | `importer/` (Scala 2.13, Spark) |

The diagram is drawn by `docs/architecture.py`; edit it and run it (needs matplotlib) to update the PNG.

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
