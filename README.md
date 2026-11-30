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

### Tests

```sh
sbt test            # unit tests
sbt it/test         # integration tests against real MySQL/OpenSearch (needs Docker)
sbt indexer/test    # indexer tests
```
