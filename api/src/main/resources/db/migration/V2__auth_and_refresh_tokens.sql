-- Lab 2: Database role separation (app_runtime) and auth / refresh token schema
-- Conventions:
--   * Flyway runs as migrator/owner role `app`; runtime DataSource connects as least-privilege `app_runtime`.
--   * All timestamp columns use TIMESTAMPTZ with no database defaults; supplied explicitly by the application Clock.

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'app_runtime') THEN
        CREATE ROLE app_runtime
            LOGIN
            NOSUPERUSER
            NOCREATEDB
            NOCREATEROLE
            NOBYPASSRLS
            PASSWORD 'app_runtime';
    END IF;
END
$$;

ALTER TABLE dealers
    ADD COLUMN password_hash TEXT NOT NULL DEFAULT '',
    ADD COLUMN role          TEXT NOT NULL DEFAULT 'DEALER',
    ADD CONSTRAINT chk_dealers_role
        CHECK (role IN ('DEALER', 'SUPPORT_READONLY', 'ADMIN'));

CREATE TABLE refresh_tokens (
    id              UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    dealer_id       UUID        NOT NULL REFERENCES dealers (id) ON DELETE CASCADE,
    token_family_id UUID        NOT NULL,
    token_hash      TEXT        NOT NULL UNIQUE,
    expires_at      TIMESTAMPTZ NOT NULL,
    revoked_at      TIMESTAMPTZ,
    replaced_by_id  UUID        REFERENCES refresh_tokens (id),
    created_at      TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_refresh_tokens_token_family_id
    ON refresh_tokens (token_family_id);

CREATE INDEX idx_refresh_tokens_dealer_id
    ON refresh_tokens (dealer_id);

REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO app_runtime;

GRANT SELECT, INSERT, UPDATE, DELETE
    ON ALL TABLES IN SCHEMA public
    TO app_runtime;

ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO app_runtime;

DO $$
BEGIN
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL ON TABLE public.flyway_schema_history FROM app_runtime;
    END IF;
END
$$;
