-- Existing sites retain explicit diagnostic grants and their original settlement mode.
-- Only the factory installation callback opts a new site into automatic access.
ALTER TABLE operator_system_state
    ADD COLUMN diagnostic_auto_grant boolean NOT NULL DEFAULT false;

ALTER TABLE account_team
    ADD COLUMN internal_use boolean NOT NULL DEFAULT false,
    ADD COLUMN denied_models text[] NOT NULL DEFAULT '{}',
    ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata) = 'object'),
    ADD CONSTRAINT account_team_internal_terms CHECK (NOT internal_use OR
        (billing_mode='POSTPAID' AND credit_limit=-1 AND credit_currency='' AND prepaid_reserve_mode='inherit')),
    ALTER COLUMN allow_protocol_conversion SET DEFAULT true;

ALTER TABLE account_api_key
    ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata) = 'object'),
    ALTER COLUMN allow_protocol_conversion SET DEFAULT true;

ALTER TABLE account_user
    ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata) = 'object');

ALTER TABLE catalog_endpoint
    ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata) = 'object'),
    ALTER COLUMN batch_timeout_release_concurrency SET DEFAULT true;

ALTER TABLE catalog_publication
    ADD COLUMN open_to_all_teams boolean NOT NULL DEFAULT false,
    ADD COLUMN allow_mixed_models boolean NOT NULL DEFAULT false,
    ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata) = 'object');

ALTER TABLE catalog_provider
    ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata) = 'object');

ALTER TABLE catalog_vendor
    ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata) = 'object');

ALTER TABLE catalog_model
    ADD COLUMN metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata) = 'object');

ALTER TABLE operator_account
    ADD COLUMN preferences jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(preferences) = 'object');

ALTER TABLE billing_request
    ADD COLUMN hold_catalog_revision bigint NOT NULL DEFAULT -1 CHECK (hold_catalog_revision >= -1);

-- A diagnostic fallback is never a commercial policy, including for older policy readers.
CREATE TABLE pricing_diagnostic_version (
    version_id uuid PRIMARY KEY,
    team_id uuid NOT NULL REFERENCES account_team(id),
    public_model varchar(256) NOT NULL REFERENCES catalog_publication(public_model),
    card_id varchar(256) NOT NULL REFERENCES pricing_card(id),
    effective_at timestamptz NOT NULL,
    create_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    last_update_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    deleted boolean NOT NULL DEFAULT false,
    UNIQUE (team_id, public_model, effective_at)
);

UPDATE system_config
SET value = jsonb_set(value, '{navigationDefaults}', '{"pins":[],"hidden":[],"folds":{}}'::jsonb),
    last_update_time = clock_timestamp()
WHERE config_key = 'site' AND NOT deleted AND NOT (value ? 'navigationDefaults');
