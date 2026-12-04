-- Source-of-truth tables, shaped after the Yelp Open Dataset.
USE yelp;

CREATE TABLE business (
  business_id   VARCHAR(64)    NOT NULL PRIMARY KEY,
  name          VARCHAR(255)   NOT NULL,
  address       VARCHAR(255),
  city          VARCHAR(100),
  state         VARCHAR(10),
  postal_code   VARCHAR(20),
  latitude      DOUBLE         NOT NULL,
  longitude     DOUBLE         NOT NULL,
  stars         DECIMAL(2,1),
  review_count  INT            NOT NULL DEFAULT 0,
  is_open       BOOLEAN        NOT NULL DEFAULT TRUE,
  categories    TEXT,
  -- Where an imported business came from (e.g. 'overture') and its id there; NULL for API-created rows.
  source        VARCHAR(32),
  source_id     VARCHAR(64),
  updated_at    TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  -- Not unique: an upsert hitting a second unique key would update the wrong row.
  KEY idx_business_source (source, source_id)
);

CREATE TABLE review (
  review_id     VARCHAR(22)    NOT NULL PRIMARY KEY,
  business_id   VARCHAR(64)    NOT NULL,
  user_id       VARCHAR(22)    NOT NULL,
  stars         TINYINT        NOT NULL,
  text          MEDIUMTEXT,
  recommended   BOOLEAN        NOT NULL DEFAULT TRUE,
  created_at    DATETIME       NOT NULL,
  updated_at    TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  -- One review per user per business (users edit it instead of adding another).
  -- Also serves lookups by business_id, as its leftmost column.
  UNIQUE KEY uq_review_business_user (business_id, user_id)
);

-- A few made-up rows so the pipeline has something to stream on first start.
INSERT INTO business (business_id, name, address, city, state, postal_code, latitude, longitude, stars, review_count, categories) VALUES
  ('b-0001', 'Trattoria Demo',   '1 Example St',  'San Francisco', 'CA', '94108', 37.7880, -122.4075, 4.5, 2, 'Restaurants, Italian'),
  ('b-0002', 'Quiet Pasta Bar',  '22 Sample Ave', 'San Francisco', 'CA', '94102', 37.7840, -122.4090, 4.0, 1, 'Restaurants, Italian, Wine Bars'),
  ('b-0003', 'Union Coffee Lab', '3 Test Blvd',   'San Francisco', 'CA', '94108', 37.7875, -122.4060, 3.5, 0, 'Coffee & Tea');

INSERT INTO review (review_id, business_id, user_id, stars, text, created_at) VALUES
  ('r-0001', 'b-0001', 'u-0001', 5, 'Quiet room, great carbonara, close to Union Square.', '2026-10-01 19:30:00'),
  ('r-0002', 'b-0001', 'u-0002', 4, 'Good pasta, a bit pricey.',                           '2026-10-12 20:10:00'),
  ('r-0003', 'b-0002', 'u-0003', 4, 'Calm wine bar with fresh pasta.',                     '2026-11-02 18:45:00');

-- Dedicated user with the privileges Debezium needs.
CREATE USER 'debezium'@'%' IDENTIFIED BY 'debezium';
GRANT SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT, LOCK TABLES
  ON *.* TO 'debezium'@'%';
FLUSH PRIVILEGES;
