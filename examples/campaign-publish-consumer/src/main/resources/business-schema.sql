CREATE TABLE campaign_draft (
  scope text NOT NULL, campaign_id text NOT NULL,
  revision bigint NOT NULL CHECK (revision > 0),
  state text NOT NULL CHECK (state IN ('DRAFT','PUBLISHED')),
  content_digest char(64) NOT NULL CHECK (content_digest ~ '^[0-9a-f]{64}$'),
  content_text text NOT NULL,
  PRIMARY KEY (scope,campaign_id)
);
CREATE TABLE campaign_publication (
  scope text NOT NULL, campaign_id text NOT NULL,
  business_key text NOT NULL, publication_id uuid NOT NULL,
  content_digest char(64) NOT NULL CHECK (content_digest ~ '^[0-9a-f]{64}$'),
  from_revision bigint NOT NULL, published_revision bigint NOT NULL,
  published_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY (scope,campaign_id), UNIQUE(scope,business_key),
  CHECK (published_revision = from_revision + 1),
  FOREIGN KEY(scope,campaign_id) REFERENCES campaign_draft(scope,campaign_id)
);
