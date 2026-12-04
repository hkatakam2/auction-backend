-- Lab 2: Database-layer tenant isolation with PostgreSQL Row-Level Security (RLS)
-- Conventions:
--   * ENABLE + FORCE ROW LEVEL SECURITY ensures even table owners/non-bypass roles are constrained when not bypassing RLS.
--   * Transaction-local GUCs (`app.current_dealer_id`, `app.current_role`) are bound via set_config(..., true).
--   * Unauthenticated login uses minimal SECURITY DEFINER function auth_lookup_dealer_by_email(TEXT).

ALTER TABLE dealers ENABLE ROW LEVEL SECURITY;
ALTER TABLE dealers FORCE ROW LEVEL SECURITY;

ALTER TABLE reservations ENABLE ROW LEVEL SECURITY;
ALTER TABLE reservations FORCE ROW LEVEL SECURITY;

ALTER TABLE reservation_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE reservation_items FORCE ROW LEVEL SECURITY;

CREATE POLICY dealers_tenant_isolation
    ON dealers
    USING (
        current_setting('app.current_role', true) IN ('ADMIN', 'SUPPORT_READONLY')
        OR id = NULLIF(current_setting('app.current_dealer_id', true), '')::uuid
    )
    WITH CHECK (
        current_setting('app.current_role', true) = 'ADMIN'
        OR id = NULLIF(current_setting('app.current_dealer_id', true), '')::uuid
    );

CREATE POLICY reservations_tenant_isolation
    ON reservations
    USING (
        current_setting('app.current_role', true) IN ('ADMIN', 'SUPPORT_READONLY')
        OR dealer_id = NULLIF(current_setting('app.current_dealer_id', true), '')::uuid
    )
    WITH CHECK (
        current_setting('app.current_role', true) = 'ADMIN'
        OR dealer_id = NULLIF(current_setting('app.current_dealer_id', true), '')::uuid
    );

CREATE POLICY reservation_items_tenant_isolation
    ON reservation_items
    USING (
        EXISTS (
            SELECT 1
            FROM reservations r
            WHERE r.id = reservation_items.reservation_id
        )
    )
    WITH CHECK (
        EXISTS (
            SELECT 1
            FROM reservations r
            WHERE r.id = reservation_items.reservation_id
        )
    );

CREATE OR REPLACE FUNCTION public.auth_lookup_dealer_by_email(p_email TEXT)
RETURNS TABLE (
    id UUID,
    email TEXT,
    password_hash TEXT,
    role TEXT
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT d.id, d.email::TEXT, d.password_hash, d.role
    FROM public.dealers d
    WHERE d.email = p_email
      AND d.status = 'ACTIVE';
$$;

ALTER FUNCTION public.auth_lookup_dealer_by_email(TEXT) OWNER TO app;
REVOKE ALL ON FUNCTION public.auth_lookup_dealer_by_email(TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.auth_lookup_dealer_by_email(TEXT) TO app_runtime;
