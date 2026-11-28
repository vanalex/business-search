# Query the local OpenSearch `businesses` index, and add businesses through the API.
# Needs curl and jq. Run `make` (or `make help`) for the list of targets.
#
# Writes go to the app (`sbt run`, API_URL) and reach OpenSearch through
# MySQL -> Debezium -> indexer, so the indexer must be running to see them in searches.
#
# Examples:
#   make search Q=pasta
#   make search Q="coffee tea" OPEN=true
#   make near Q=coffee DIST=500m
#   make near LAT=37.7840 LON=-122.4090 DIST=2km
#   make doc ID=b-0001
#   make search Q=pasta RAW=1          # full JSON response instead of a table
#   make seed                          # load seed/businesses.json
#   make gen N=200                     # 200 generated businesses around LAT/LON
#   make put ID=b-0100 NAME="Taco Spot" CAT="Restaurants, Mexican" OPEN=false

OS_URL ?= http://localhost:9200
API_URL ?= http://localhost:8090
INDEX  ?= businesses
SIZE   ?= 10

Q      ?=
OPEN   ?=
ID     ?= b-0001
CAT    ?= Restaurants
CITY   ?= San Francisco

# Default point for `near`: Union Square, San Francisco.
LAT    ?= 37.7880
LON    ?= -122.4075
DIST   ?= 1km

# Writes. `put` also uses ID, CAT (comma-separated), CITY, LAT, LON and OPEN.
NAME   ?=
ADDR   ?=
STATE  ?= CA
ZIP    ?=
FILE   ?= seed/businesses.json
N      ?= 50
SPREAD ?= 0.02   # `gen`: max offset in degrees from LAT/LON (0.02 is about 2 km)
# `gen` ids are PREFIX-00001...; a fresh prefix per run so each run adds new businesses.
ifndef PREFIX
  PREFIX := g$(shell date +%s)
endif

CURL := curl -fsS -H 'Content-Type: application/json'
TAB  := $(shell printf '\t')

# Turns a search response into a table: id, name, city, stars, open/closed, distance or score.
HITS_JQ = "\(.hits.total.value) hit(s)", (.hits.hits[] | [ \
  ._id, \
  ._source.name, \
  (._source.city // "-"), \
  ((._source.stars // "-") | tostring), \
  (if ._source.is_open then "open" else "closed" end), \
  (if .sort then "\(.sort[0] | round) m" else "score \((._score // 0) * 100 | round / 100)" end) \
  ] | @tsv)

ifeq ($(RAW),1)
  FORMAT = jq .
else
  FORMAT = jq -r '$(HITS_JQ)' | column -t -s '$(TAB)'
endif

# Search body: full-text on name/categories/address/reviews (match_all when Q is empty),
# optional is_open filter, and for `near` a distance filter plus nearest-first sort.
SEARCH_JQ = { \
  size: $$size, \
  query: { bool: { \
    must: (if $$q == "" then { match_all: {} } \
           else { multi_match: { query: $$q, fields: ["name^3", "categories^2", "address", "review_text"] } } end), \
    filter: ( \
      (if $$open == "" then [] else [{ term: { is_open: ($$open == "true") } }] end) + \
      (if $$near == "" then [] else [{ geo_distance: { distance: $$dist, location: { lat: $$lat, lon: $$lon } } }] end) \
    ) \
  } } \
  } + (if $$near == "" then {} else { sort: [{ _geo_distance: { location: { lat: $$lat, lon: $$lon }, unit: "m" } }] } end)

# $(call SEARCH_BODY,near) adds the distance filter and sort.
SEARCH_BODY = jq -n --arg q '$(Q)' --arg open '$(OPEN)' --argjson size $(SIZE) \
  --arg near '$(1)' --argjson lat $(LAT) --argjson lon $(LON) --arg dist '$(DIST)' '$(SEARCH_JQ)'

.DEFAULT_GOAL := help
.PHONY: help health indices mapping count all doc search near category city put seed gen

help: ## Show this help
	@echo "OpenSearch queries ($(OS_URL)/$(INDEX)):"
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{ printf "  make %-10s %s\n", $$1, $$2 }'
	@echo "Variables: Q OPEN=true|false ID CAT CITY LAT LON DIST SIZE RAW=1 OS_URL INDEX"
	@echo "Writes ($(API_URL)): NAME ADDR STATE ZIP FILE N SPREAD PREFIX API_URL"

health: ## Cluster health
	@$(CURL) '$(OS_URL)/_cluster/health?pretty'

indices: ## List indices with document counts
	@$(CURL) '$(OS_URL)/_cat/indices?v&s=index'

mapping: ## Show the index mapping
	@$(CURL) '$(OS_URL)/$(INDEX)/_mapping' | jq .

count: ## Number of indexed businesses
	@$(CURL) '$(OS_URL)/$(INDEX)/_count' | jq .count

all: ## List businesses (up to SIZE)
	@$(SEARCH_BODY) | $(CURL) '$(OS_URL)/$(INDEX)/_search' -d @- | $(FORMAT)

doc: ## Show one business: ID=b-0001
	@$(CURL) '$(OS_URL)/$(INDEX)/_doc/$(ID)' | jq ._source

search: ## Full-text search: Q=pasta [OPEN=true]
	@$(SEARCH_BODY) | $(CURL) '$(OS_URL)/$(INDEX)/_search' -d @- | $(FORMAT)

near: ## Nearest first within DIST of LAT/LON: [Q=coffee] [DIST=500m] [OPEN=true]
	@$(call SEARCH_BODY,near) | $(CURL) '$(OS_URL)/$(INDEX)/_search' -d @- | $(FORMAT)

category: ## Exact category: CAT=Italian
	@jq -n --arg cat '$(CAT)' --argjson size $(SIZE) '{ size: $$size, query: { term: { "categories.raw": $$cat } } }' \
	  | $(CURL) '$(OS_URL)/$(INDEX)/_search' -d @- | $(FORMAT)

city: ## Exact city: CITY="San Francisco"
	@jq -n --arg city '$(CITY)' --argjson size $(SIZE) '{ size: $$size, query: { term: { city: $$city } } }' \
	  | $(CURL) '$(OS_URL)/$(INDEX)/_search' -d @- | $(FORMAT)

# --------------------------------------------------------------- writes --

# Summarises a batch response: counts per status, then each rejected item with its errors.
BATCH_JQ = "\(.accepted) accepted, \(.rejected) rejected: " \
  + ([.results | group_by(.status)[] | "\(.[0].status)=\(length)"] | join(" ")), \
  (.results[] | select(.status == "rejected") | "  \(.business_id // "?"): " + ([.errors[] | "\(.field) \(.message)"] | join("; ")))

put: ## Upsert one business: ID=b-0100 NAME="Taco Spot" [CAT="Restaurants, Mexican"] [ADDR CITY LAT LON OPEN=false]
	$(if $(filter command line,$(origin ID)),,$(error put needs an explicit ID=..., so it does not overwrite $(ID)))
	$(if $(NAME),,$(error put needs NAME=...))
	@jq -n --arg id '$(ID)' --arg name '$(NAME)' --arg addr '$(ADDR)' --arg city '$(CITY)' \
	  --arg state '$(STATE)' --arg zip '$(ZIP)' --arg cats '$(CAT)' --arg open '$(OPEN)' \
	  --argjson lat $(LAT) --argjson lon $(LON) \
	  '{ business_id: $$id, name: $$name, address: $$addr, city: $$city, state: $$state, postal_code: $$zip, \
	     location: { lat: $$lat, lon: $$lon }, \
	     categories: ($$cats | split(",") | map(gsub("^\\s+|\\s+$$"; "")) | map(select(. != ""))), \
	     is_open: ($$open != "false") }' \
	  | curl -sS -X PUT -H 'Content-Type: application/json' -w '\nHTTP %{http_code}\n' '$(API_URL)/v1/businesses/$(ID)' -d @-

seed: ## Upsert the businesses in FILE (default seed/businesses.json, {"items": [...]}, max 500)
	@$(CURL) '$(API_URL)/v1/businesses/batch' -d @'$(FILE)' | jq -r '$(BATCH_JQ)'

gen: ## Upsert N made-up businesses within SPREAD degrees of LAT/LON: [N=200] [SPREAD=0.05]
	@batches=$$(jq -nc --argjson n $(N) --arg prefix '$(PREFIX)' --argjson lat $(LAT) --argjson lon $(LON) \
	  --argjson spread $(strip $(SPREAD)) --arg city '$(CITY)' --arg state '$(STATE)' '$(GEN_JQ)') || exit 1; \
	  echo "$$batches" | while read -r batch; do \
	      resp=$$(echo "$$batch" | $(CURL) '$(API_URL)/v1/businesses/batch' -d @-) || exit 1; \
	      echo "$$resp" | jq -r '$(BATCH_JQ)'; \
	    done
	@echo "ids: $(PREFIX)-00001 .. $(PREFIX)-$$(printf '%05d' $(N))"

# Deterministic pseudo-random businesses (jq has no RNG): each field hashes the item number
# with its own multiplier. Prints one {"items": [...]} batch of up to 500 per line.
GEN_JQ = \
  def pick($$i; $$m; $$xs): $$xs[(($$i * $$m) % 1000003) % ($$xs | length)]; \
  def frac($$i; $$m): ((($$i * $$m) % 1000003) / 1000003); \
  def kinds: [ \
    { noun: "Trattoria",   cats: ["Restaurants", "Italian"] }, \
    { noun: "Pizzeria",    cats: ["Restaurants", "Pizza", "Italian"] }, \
    { noun: "Taqueria",    cats: ["Restaurants", "Mexican", "Tacos"] }, \
    { noun: "Sushi Bar",   cats: ["Restaurants", "Japanese", "Sushi Bars"] }, \
    { noun: "Ramen Shop",  cats: ["Restaurants", "Japanese", "Ramen"] }, \
    { noun: "Noodle House", cats: ["Restaurants", "Chinese", "Noodles"] }, \
    { noun: "Thai Kitchen", cats: ["Restaurants", "Thai"] }, \
    { noun: "Pho",         cats: ["Restaurants", "Vietnamese", "Soup"] }, \
    { noun: "Curry House", cats: ["Restaurants", "Indian"] }, \
    { noun: "Burger Joint", cats: ["Restaurants", "Burgers", "American"] }, \
    { noun: "Diner",       cats: ["Restaurants", "Diners", "Breakfast & Brunch"] }, \
    { noun: "Coffee Roasters", cats: ["Coffee & Tea", "Cafes"] }, \
    { noun: "Bakery",      cats: ["Bakeries", "Desserts"] }, \
    { noun: "Wine Bar",    cats: ["Wine Bars", "Bars"] }, \
    { noun: "Taproom",     cats: ["Bars", "Breweries", "Beer Bar"] }, \
    { noun: "Juice Bar",   cats: ["Juice Bars & Smoothies", "Vegan"] } ]; \
  def words: ["Golden", "Little", "Blue Door", "Corner", "Sunny", "Harbor", "Hilltop", "Old Town", \
    "Fog City", "Lucky", "Copper", "Green Leaf", "Red Lantern", "Silver", "Bayside", "Cable Car"]; \
  def streets: ["Market St", "Mission St", "Valencia St", "Geary Blvd", "Polk St", "Divisadero St", \
    "Columbus Ave", "Irving St", "Haight St", "Folsom St", "Clement St", "24th St"]; \
  [ range(1; $$n + 1) as $$i | pick($$i; 7919; kinds) as $$k | { \
      business_id: "\($$prefix)-\($$i | tostring | ("0000" + .)[-5:])", \
      name: "\(pick($$i; 104729; words)) \($$k.noun)", \
      address: "\(100 + ($$i * 37 % 3900)) \(pick($$i; 15485863; streets))", \
      city: $$city, state: $$state, \
      location: { \
        lat: ((($$lat + (frac($$i; 48271) * 2 - 1) * $$spread) * 1e6 | round) / 1e6), \
        lon: ((($$lon + (frac($$i; 69621) * 2 - 1) * $$spread) * 1e6 | round) / 1e6) }, \
      categories: $$k.cats, \
      is_open: (frac($$i; 16807) > 0.15) \
    } ] | range(0; length; 500) as $$s | { items: .[$$s:$$s + 500] }
