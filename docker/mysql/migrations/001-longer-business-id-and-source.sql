-- For a MySQL volume created before this change (init scripts only run on an empty volume).
-- Apply with: make migrate
USE yelp;

ALTER TABLE business
  MODIFY business_id VARCHAR(64) NOT NULL,
  ADD COLUMN source    VARCHAR(32) AFTER categories,
  ADD COLUMN source_id VARCHAR(64) AFTER source,
  ADD KEY idx_business_source (source, source_id);

ALTER TABLE review
  MODIFY business_id VARCHAR(64) NOT NULL;
