-- Fix for V19: after a school request, a pooled connection keeps app.current_school_id as ''
-- (not NULL). PostgreSQL may evaluate ''::bigint even though the policy first checks for '',
-- so the next request without a school failed with "invalid input syntax for type bigint".
-- Superuser connections skip row-level security, which is why this went unnoticed.
-- NULLIF turns '' into NULL before the cast. Meaning is unchanged: no school set = no filter.
DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['school_classes', 'school_papers', 'school_enrolments',
                             'school_invites', 'school_paper_attempts'] LOOP
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON %I', t);
        EXECUTE format($p$
            CREATE POLICY tenant_isolation ON %I
            USING (
                NULLIF(current_setting('app.current_school_id', true), '') IS NULL
                OR school_id = NULLIF(current_setting('app.current_school_id', true), '')::bigint
            )
        $p$, t);
    END LOOP;
END $$;
