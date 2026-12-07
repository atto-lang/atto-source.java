-- v0 experimental durable actor storage. Apply explicitly; never from an actor callback.
-- Tenant identity is part of every primary/foreign key; adapters must still authorize callers.
CREATE TABLE IF NOT EXISTS ores_durable_actor (
  tenant_id text NOT NULL, workflow_id text NOT NULL, run_id text NOT NULL, node_id text NOT NULL,
  activation_epoch bigint NOT NULL DEFAULT 0 CHECK (activation_epoch >= 0),
  -- Durable control-plane wake obligation; notifications are only hints.
  activation_wake_revision bigint NOT NULL DEFAULT 0 CHECK (activation_wake_revision >= 0),
  activation_wake_delivered_revision bigint NOT NULL DEFAULT 0 CHECK (activation_wake_delivered_revision >= 0),
  activation_wake_claim_revision bigint NOT NULL DEFAULT 0 CHECK (activation_wake_claim_revision >= 0),
  activation_wake_claim_token text,
  activation_wake_claim_until timestamptz,
  active boolean NOT NULL DEFAULT false,
  lease_owner text,
  lease_expires_at timestamptz,
  state_version bigint NOT NULL DEFAULT 0 CHECK (state_version >= 0),
  format_version integer NOT NULL DEFAULT 0 CHECK (format_version = 0),
  state_schema_version integer NOT NULL CHECK (state_schema_version >= 0),
  code_generation text NOT NULL,
  encoded_state bytea NOT NULL,
  PRIMARY KEY (tenant_id, workflow_id, run_id, node_id)
);

-- Upgrade-safe additions for databases created by an earlier v0 draft.
ALTER TABLE ores_durable_actor
  ADD COLUMN IF NOT EXISTS activation_wake_revision bigint NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS activation_wake_delivered_revision bigint NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS activation_wake_claim_revision bigint NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS activation_wake_claim_token text,
  ADD COLUMN IF NOT EXISTS activation_wake_claim_until timestamptz;

DO $wake$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'ores_durable_actor_wake_revision_nonnegative'
      AND conrelid = 'ores_durable_actor'::regclass
  ) THEN
    ALTER TABLE ores_durable_actor
      ADD CONSTRAINT ores_durable_actor_wake_revision_nonnegative
      CHECK (activation_wake_revision >= 0);
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'ores_durable_actor_wake_delivered_nonnegative'
      AND conrelid = 'ores_durable_actor'::regclass
  ) THEN
    ALTER TABLE ores_durable_actor
      ADD CONSTRAINT ores_durable_actor_wake_delivered_nonnegative
      CHECK (activation_wake_delivered_revision >= 0);
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'ores_durable_actor_wake_claim_revision_nonnegative'
      AND conrelid = 'ores_durable_actor'::regclass
  ) THEN
    ALTER TABLE ores_durable_actor
      ADD CONSTRAINT ores_durable_actor_wake_claim_revision_nonnegative
      CHECK (activation_wake_claim_revision >= 0);
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'ores_durable_actor_wake_revision_order'
      AND conrelid = 'ores_durable_actor'::regclass
  ) THEN
    ALTER TABLE ores_durable_actor
      ADD CONSTRAINT ores_durable_actor_wake_revision_order
      CHECK (activation_wake_delivered_revision <= activation_wake_revision);
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conname = 'ores_durable_actor_wake_claim_shape'
      AND conrelid = 'ores_durable_actor'::regclass
  ) THEN
    ALTER TABLE ores_durable_actor
      ADD CONSTRAINT ores_durable_actor_wake_claim_shape
      CHECK (
        (activation_wake_claim_token IS NULL
          AND activation_wake_claim_until IS NULL
          AND activation_wake_claim_revision = 0)
        OR
        (activation_wake_claim_token IS NOT NULL
          AND length(activation_wake_claim_token) BETWEEN 1 AND 128
          AND activation_wake_claim_until IS NOT NULL
          AND activation_wake_claim_revision > activation_wake_delivered_revision
          AND activation_wake_claim_revision <= activation_wake_revision)
      );
  END IF;
END $wake$;

CREATE INDEX IF NOT EXISTS ores_durable_pending_activation_wakes
  ON ores_durable_actor (activation_wake_revision, tenant_id, workflow_id, run_id, node_id)
  WHERE activation_wake_revision > activation_wake_delivered_revision;

CREATE TABLE IF NOT EXISTS ores_durable_inbox (
  sequence_number bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id text NOT NULL, workflow_id text NOT NULL, run_id text NOT NULL, node_id text NOT NULL,
  delivery_id text NOT NULL, payload bytea NOT NULL, consumed boolean NOT NULL DEFAULT false,
  PRIMARY KEY (tenant_id, workflow_id, run_id, node_id, delivery_id),
  FOREIGN KEY (tenant_id, workflow_id, run_id, node_id)
    REFERENCES ores_durable_actor (tenant_id, workflow_id, run_id, node_id)
);
CREATE INDEX IF NOT EXISTS ores_durable_pending_inbox
  ON ores_durable_inbox (tenant_id, workflow_id, run_id, node_id, sequence_number) WHERE NOT consumed;
CREATE TABLE IF NOT EXISTS ores_durable_outbox (
  tenant_id text NOT NULL, workflow_id text NOT NULL, run_id text NOT NULL, node_id text NOT NULL,
  intent_id text NOT NULL, idempotency_key text NOT NULL, payload bytea NOT NULL,
  receipt_id text,
  PRIMARY KEY (tenant_id, workflow_id, run_id, node_id, intent_id),
  UNIQUE (tenant_id, workflow_id, run_id, node_id, idempotency_key),
  FOREIGN KEY (tenant_id, workflow_id, run_id, node_id)
    REFERENCES ores_durable_actor (tenant_id, workflow_id, run_id, node_id)
);
CREATE INDEX IF NOT EXISTS ores_durable_unacknowledged_outbox
  ON ores_durable_outbox (tenant_id, workflow_id, run_id, node_id) WHERE receipt_id IS NULL;

-- Workflow routing requires a unique tuple for an outstanding (installation,repo,sha,ref).
-- Multiple independent workflows may coexist if they target different SHA/ref pairs.
CREATE TABLE IF NOT EXISTS ores_durable_webhook_expectation (
  tenant_id text NOT NULL, workflow_id text NOT NULL, run_id text NOT NULL, node_id text NOT NULL,
  installation_id bigint NOT NULL CHECK (installation_id > 0),
  repository_id bigint NOT NULL CHECK (repository_id > 0),
  expected_sha text NOT NULL CHECK (expected_sha ~ '^[0-9a-f]{40}$'),
  expected_ref text NOT NULL CHECK (left(expected_ref,11) = 'refs/heads/'),
  iteration integer NOT NULL CHECK (iteration > 0),
  expected_state_version bigint NOT NULL CHECK (expected_state_version >= 0),
  stage text NOT NULL CHECK (stage IN ('waiting_webhook','closed')),
  PRIMARY KEY (tenant_id,workflow_id,run_id,node_id),
  FOREIGN KEY (tenant_id,workflow_id,run_id,node_id)
    REFERENCES ores_durable_actor (tenant_id,workflow_id,run_id,node_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS ores_durable_unique_waiting_webhook
  ON ores_durable_webhook_expectation (installation_id,repository_id,expected_sha,expected_ref)
  WHERE stage='waiting_webhook';

-- Claims are advisory leases for external effect dispatch, not exactly-once guarantees.
ALTER TABLE ores_durable_outbox
  ADD COLUMN IF NOT EXISTS claim_token text,
  ADD COLUMN IF NOT EXISTS claim_until timestamptz,
  ADD COLUMN IF NOT EXISTS claim_epoch bigint,
  ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0;

-- GitHub deliveries are unique across workflow actors for the same App
-- installation; keep this idempotency ledger even after the inbox is consumed.
CREATE TABLE IF NOT EXISTS ores_durable_github_delivery (
  installation_id bigint NOT NULL CHECK (installation_id > 0),
  delivery_id text NOT NULL,
  repository_id bigint NOT NULL CHECK (repository_id > 0),
  tenant_id text NOT NULL,
  expected_sha text NOT NULL,
  expected_ref text NOT NULL,
  workflow_id text NOT NULL,
  run_id text NOT NULL,
  node_id text NOT NULL,
  PRIMARY KEY (installation_id, delivery_id)
);
