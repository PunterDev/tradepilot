-- Operator-run authorization after V032 under the exclusive writer hold.
-- The login is staged as NOLOGIN. Set credentials separately after readback.
\set ON_ERROR_STOP on
\if :{?recovery_provider_profile}
\else
    \echo 'recovery_provider_profile is required'
    \quit 3
\endif
BEGIN;
SET LOCAL search_path = pg_catalog, public;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';
SET LOCAL transaction_timeout = '45s';
SELECT set_config('tradepilot.recovery_provider_profile', :'recovery_provider_profile', true);

DO $preflight$
DECLARE
    profile text := current_setting('tradepilot.recovery_provider_profile', true);
    expected_creator text;
    expected_grantor text;
BEGIN
    IF profile = 'local-postgres-17' THEN
        expected_creator := 'synthetic';
        expected_grantor := 'postgres';
    ELSIF profile = 'supabase-managed-pg17' THEN
        expected_creator := 'postgres';
        expected_grantor := 'supabase_admin';
    ELSE
        RAISE EXCEPTION 'Unapproved recovery provider profile';
    END IF;
    IF session_user <> expected_creator OR current_user <> expected_creator
       OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname = expected_creator AND rolcreaterole AND NOT rolsuper)
       OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname = expected_grantor) THEN
        RAISE EXCEPTION 'Recovery provider profile does not match the non-superuser role administrator';
    END IF;
    IF NOT COALESCE((SELECT count(*) = 32 AND count(DISTINCT version) = 32 AND bool_and(success)
       AND bool_and(version ~ '^0(0[1-9]|[12][0-9]|3[0-2])$')
       AND count(*) FILTER (WHERE version = '030' AND checksum = 558482027) = 1
       AND count(*) FILTER (WHERE version = '031' AND checksum = -1052806882) = 1
       AND count(*) FILTER (WHERE version = '032' AND checksum = 1201497073) = 1
    FROM public.flyway_schema_history), false) THEN
        RAISE EXCEPTION 'Expected successful Flyway history V001-V032';
    END IF;
    IF EXISTS (
        SELECT FROM pg_roles WHERE rolname IN ('tradepilot_settlement_recovery', 'tradepilot_reversal_owner')
    ) THEN
        RAISE EXCEPTION 'Recovery role already exists';
    END IF;
    IF (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind = 'r' AND c.relrowsecurity
          AND c.relname IN ('async_ai_credit_settlement', 'ai_credit_usage', 'users',
                            'ai_trade_reviews', 'ai_trade_analyses', 'ai_coach_snapshot', 'flyway_schema_history')) <> 7 THEN
        RAISE EXCEPTION 'Expected RLS on the recovery and Flyway relations';
    END IF;
    IF EXISTS (
        SELECT FROM pg_policies WHERE schemaname = 'public'
          AND tablename IN ('async_ai_credit_settlement', 'ai_credit_usage', 'users',
                            'ai_trade_reviews', 'ai_trade_analyses', 'ai_coach_snapshot', 'flyway_schema_history')
          AND 'public' = ANY(roles)
    ) THEN
        RAISE EXCEPTION 'Unexpected PUBLIC policy on a recovery relation';
    END IF;
END
$preflight$;

CREATE ROLE tradepilot_settlement_recovery
    NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    CONNECTION LIMIT 3;
CREATE ROLE tradepilot_reversal_owner
    NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;

-- PG 16+ adds one ADMIN-only edge back to a CREATEROLE administrator.
-- Supabase's documented hosted grantor is supabase_admin.
DO $membership_preflight$
DECLARE
    profile text := current_setting('tradepilot.recovery_provider_profile', true);
    expected_creator text := CASE current_setting('tradepilot.recovery_provider_profile', true)
        WHEN 'local-postgres-17' THEN 'synthetic' WHEN 'supabase-managed-pg17' THEN 'postgres' END;
    expected_grantor text := CASE current_setting('tradepilot.recovery_provider_profile', true)
        WHEN 'local-postgres-17' THEN 'postgres' WHEN 'supabase-managed-pg17' THEN 'supabase_admin' END;
    target text;
    total integer;
    matching integer;
BEGIN
    IF profile NOT IN ('local-postgres-17', 'supabase-managed-pg17') THEN
        RAISE EXCEPTION 'Unapproved recovery provider profile';
    END IF;
    FOREACH target IN ARRAY ARRAY['tradepilot_settlement_recovery', 'tradepilot_reversal_owner'] LOOP
        SELECT count(*), count(*) FILTER (WHERE member_role.rolname = expected_creator
                    AND grantor_role.rolname = expected_grantor AND m.admin_option
                    AND NOT m.inherit_option AND NOT m.set_option)
          INTO total, matching
          FROM pg_auth_members m
          JOIN pg_roles target_role ON target_role.oid = m.roleid
          JOIN pg_roles member_role ON member_role.oid = m.member
          JOIN pg_roles grantor_role ON grantor_role.oid = m.grantor
         WHERE target_role.rolname = target OR member_role.rolname = target;
        IF total <> 1 OR matching <> 1 THEN
            RAISE EXCEPTION 'Unexpected automatic CREATEROLE membership for %', target;
        END IF;
    END LOOP;
END
$membership_preflight$;

-- Temporary SET permits owner transfer and owner-scoped EXECUTE grant only.
GRANT tradepilot_reversal_owner TO CURRENT_USER
    WITH ADMIN FALSE, INHERIT FALSE, SET TRUE;
GRANT USAGE ON SCHEMA public TO tradepilot_reversal_owner, tradepilot_settlement_recovery;

-- Start from no direct relation/sequence authority on the one-shot recovery login.
-- Inherited access is separately rejected by the role-membership and effective-ACL guards.
REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA public FROM tradepilot_settlement_recovery;
REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public FROM tradepilot_settlement_recovery;

GRANT SELECT (debit_id, job_kind, resource_id, allowance_plan, allowance_start, allowance_end, state, deadline, settled_at, monthly_restored)
    ON public.async_ai_credit_settlement TO tradepilot_reversal_owner;
GRANT UPDATE (state, settled_at, monthly_restored)
    ON public.async_ai_credit_settlement TO tradepilot_reversal_owner;
GRANT SELECT (id, user_id, feature, credits, monthly_credits, purchased_credits)
    ON public.ai_credit_usage TO tradepilot_reversal_owner;
GRANT SELECT (id, plan, subscription_status, current_period_start, current_period_end, stripe_customer_id, stripe_subscription_id, stripe_cancel_at, pro_until, purchased_ai_credits_balance)
    ON public.users TO tradepilot_reversal_owner;
GRANT UPDATE (purchased_ai_credits_balance, updated_at)
    ON public.users TO tradepilot_reversal_owner;
GRANT SELECT (id, user_id, status, summary)
    ON public.ai_trade_reviews TO tradepilot_reversal_owner;
GRANT UPDATE (status, error_message)
    ON public.ai_trade_reviews TO tradepilot_reversal_owner;
GRANT SELECT (id, user_id, status, summary)
    ON public.ai_trade_analyses TO tradepilot_reversal_owner;
GRANT UPDATE (status, error_message)
    ON public.ai_trade_analyses TO tradepilot_reversal_owner;
GRANT SELECT (id, user_id, status, snapshot_type, ai_response_json)
    ON public.ai_coach_snapshot TO tradepilot_reversal_owner;
GRANT UPDATE (status, error_message)
    ON public.ai_coach_snapshot TO tradepilot_reversal_owner;
GRANT SELECT (version, checksum, success)
    ON public.flyway_schema_history TO tradepilot_settlement_recovery;

-- V017 also protected Flyway metadata. Only version, checksum and success are granted.
CREATE POLICY recovery_select ON public.flyway_schema_history
    FOR SELECT TO tradepilot_settlement_recovery USING (true);

CREATE POLICY recovery_select ON public.async_ai_credit_settlement
    FOR SELECT TO tradepilot_reversal_owner
    USING ((state IN ('QUEUED', 'RUNNING') AND deadline <= (transaction_timestamp() AT TIME ZONE 'UTC')) OR (state = 'REVERSED' AND settled_at = (transaction_timestamp() AT TIME ZONE 'UTC')));

CREATE POLICY recovery_update ON public.async_ai_credit_settlement
    FOR UPDATE TO tradepilot_reversal_owner
    USING (state IN ('QUEUED', 'RUNNING') AND deadline <= (transaction_timestamp() AT TIME ZONE 'UTC'))
    WITH CHECK (deadline <= (transaction_timestamp() AT TIME ZONE 'UTC') AND state = 'REVERSED' AND settled_at = (transaction_timestamp() AT TIME ZONE 'UTC'));

CREATE POLICY recovery_select ON public.ai_credit_usage
    FOR SELECT TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    WHERE s.debit_id = ai_credit_usage.id AND s.state IN ('QUEUED', 'RUNNING')
));

CREATE POLICY recovery_select ON public.users
    FOR SELECT TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = users.id
));

CREATE POLICY recovery_update ON public.users
    FOR UPDATE TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = users.id
))
    WITH CHECK (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = users.id
) AND purchased_ai_credits_balance >= 0);

CREATE POLICY recovery_select ON public.ai_trade_reviews
    FOR SELECT TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_trade_reviews.user_id AND s.resource_id = ai_trade_reviews.id
      AND s.job_kind IN ('TRADE_REVIEW')
));

CREATE POLICY recovery_update ON public.ai_trade_reviews
    FOR UPDATE TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_trade_reviews.user_id AND s.resource_id = ai_trade_reviews.id
      AND s.job_kind IN ('TRADE_REVIEW')
) AND status IN ('PENDING', 'PROCESSING'))
    WITH CHECK (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_trade_reviews.user_id AND s.resource_id = ai_trade_reviews.id
      AND s.job_kind IN ('TRADE_REVIEW')
) AND status = 'FAILED');

CREATE POLICY recovery_select ON public.ai_trade_analyses
    FOR SELECT TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_trade_analyses.user_id AND s.resource_id = ai_trade_analyses.id
      AND s.job_kind IN ('TRADE_ANALYSIS')
));

CREATE POLICY recovery_update ON public.ai_trade_analyses
    FOR UPDATE TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_trade_analyses.user_id AND s.resource_id = ai_trade_analyses.id
      AND s.job_kind IN ('TRADE_ANALYSIS')
) AND status IN ('PENDING', 'PROCESSING'))
    WITH CHECK (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_trade_analyses.user_id AND s.resource_id = ai_trade_analyses.id
      AND s.job_kind IN ('TRADE_ANALYSIS')
) AND status = 'FAILED');

CREATE POLICY recovery_select ON public.ai_coach_snapshot
    FOR SELECT TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_coach_snapshot.user_id AND s.resource_id = ai_coach_snapshot.id
      AND s.job_kind IN ('DAILY_COACH', 'WEEKLY_COACH')
      AND ((s.job_kind = 'DAILY_COACH' AND ai_coach_snapshot.snapshot_type = 'DAILY')
        OR (s.job_kind = 'WEEKLY_COACH' AND ai_coach_snapshot.snapshot_type = 'WEEKLY'))
));

CREATE POLICY recovery_update ON public.ai_coach_snapshot
    FOR UPDATE TO tradepilot_reversal_owner
    USING (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_coach_snapshot.user_id AND s.resource_id = ai_coach_snapshot.id
      AND s.job_kind IN ('DAILY_COACH', 'WEEKLY_COACH')
      AND ((s.job_kind = 'DAILY_COACH' AND ai_coach_snapshot.snapshot_type = 'DAILY')
        OR (s.job_kind = 'WEEKLY_COACH' AND ai_coach_snapshot.snapshot_type = 'WEEKLY'))
) AND status IN ('PENDING', 'PROCESSING'))
    WITH CHECK (EXISTS (
    SELECT 1 FROM public.async_ai_credit_settlement s
    JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.state IN ('QUEUED', 'RUNNING') AND d.user_id = ai_coach_snapshot.user_id AND s.resource_id = ai_coach_snapshot.id
      AND s.job_kind IN ('DAILY_COACH', 'WEEKLY_COACH')
      AND ((s.job_kind = 'DAILY_COACH' AND ai_coach_snapshot.snapshot_type = 'DAILY')
        OR (s.job_kind = 'WEEKLY_COACH' AND ai_coach_snapshot.snapshot_type = 'WEEKLY'))
) AND status = 'FAILED');

GRANT SELECT (debit_id, state, deadline) ON public.async_ai_credit_settlement TO tradepilot_settlement_recovery;
CREATE POLICY recovery_discovery ON public.async_ai_credit_settlement
    FOR SELECT TO tradepilot_settlement_recovery
    USING (state IN ('QUEUED', 'RUNNING') AND deadline <= (transaction_timestamp() AT TIME ZONE 'UTC'));

-- The role owning this function has row/column grants only on recovery data.
CREATE FUNCTION public.recover_expired_ai_credit(target_debit bigint)
RETURNS boolean
LANGUAGE plpgsql VOLATILE SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $reversal$
DECLARE
    owner_id bigint;
    owner_row record;
    debit_row record;
    effective_at timestamp := pg_catalog.transaction_timestamp() AT TIME ZONE 'UTC';
    is_pro boolean := false;
    period_start timestamp := pg_catalog.date_trunc('month', effective_at);
    months_since_anchor integer;
    restore_monthly boolean;
    message text;
BEGIN
    IF session_user <> 'tradepilot_settlement_recovery' OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_locks
        WHERE pid = pg_catalog.pg_backend_pid() AND locktype = 'advisory' AND mode = 'ExclusiveLock'
          AND granted AND classid = 1414550083::oid AND objid = 1::oid AND objsubid = 2
    ) THEN
        RAISE EXCEPTION 'Recovery session does not own the advisory lock' USING ERRCODE = '42501';
    END IF;
    -- Hold the same lock through commit even if the session lock is released.
    PERFORM pg_catalog.pg_advisory_xact_lock(1414550083, 1);

    SELECT d.user_id INTO owner_id
    FROM public.async_ai_credit_settlement s JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.debit_id = target_debit AND s.state IN ('QUEUED', 'RUNNING') AND s.deadline <= effective_at;
    IF NOT FOUND THEN RETURN false; END IF;

    -- Keep the lock order used by the normal settlement path and reload after locking.
    SELECT id, plan, subscription_status, current_period_start, current_period_end,
           stripe_customer_id, stripe_subscription_id, stripe_cancel_at, pro_until
    INTO STRICT owner_row FROM public.users WHERE id = owner_id FOR UPDATE;

    SELECT s.job_kind, s.resource_id, s.allowance_plan, s.allowance_start, s.allowance_end,
           s.settled_at, s.monthly_restored, d.feature, d.credits, d.monthly_credits, d.purchased_credits
    INTO debit_row
    FROM public.async_ai_credit_settlement s JOIN public.ai_credit_usage d ON d.id = s.debit_id
    WHERE s.debit_id = target_debit AND d.user_id = owner_id
      AND s.state IN ('QUEUED', 'RUNNING') AND s.deadline <= effective_at
    FOR UPDATE OF s;
    IF NOT FOUND THEN RETURN false; END IF;

    -- The function accepts an immutable debit key only. Prove its persisted allocation
    -- conserves the original charge and is for the feature represented by this job kind.
    IF debit_row.settled_at IS NOT NULL OR debit_row.monthly_restored
       OR debit_row.allowance_start IS NULL OR debit_row.allowance_end IS NULL
       OR debit_row.allowance_end <= debit_row.allowance_start
       OR debit_row.allowance_plan NOT IN ('FREE', 'PRO')
       OR debit_row.credits IS NULL OR debit_row.monthly_credits IS NULL OR debit_row.purchased_credits IS NULL
       OR debit_row.credits <= 0 OR debit_row.monthly_credits < 0 OR debit_row.purchased_credits < 0
       OR debit_row.credits::bigint <> debit_row.monthly_credits::bigint + debit_row.purchased_credits::bigint
       OR (CASE debit_row.job_kind
           WHEN 'TRADE_REVIEW' THEN debit_row.feature = 'AI_TRADE_REVIEW'
           WHEN 'TRADE_ANALYSIS' THEN debit_row.feature = 'AI_TRADE_REVIEW'
           WHEN 'DAILY_COACH' THEN debit_row.feature = 'DAILY_COACH'
           WHEN 'WEEKLY_COACH' THEN debit_row.feature = 'WEEKLY_COACH'
           ELSE false
       END) IS NOT TRUE THEN
        RAISE EXCEPTION 'Recovery debit identity or allocation is inconsistent';
    END IF;

    -- Each predicate mirrors JobKind and hasDurableResult in AsyncAiCreditRecovery.
    CASE debit_row.job_kind
        WHEN 'TRADE_REVIEW' THEN
            IF EXISTS (SELECT FROM public.ai_trade_reviews
                WHERE id = debit_row.resource_id AND user_id = owner_id AND status = 'COMPLETED'
                  AND nullif(trim(summary), '') IS NOT NULL) THEN RETURN false; END IF;
        WHEN 'TRADE_ANALYSIS' THEN
            IF EXISTS (SELECT FROM public.ai_trade_analyses
                WHERE id = debit_row.resource_id AND user_id = owner_id AND status = 'COMPLETED'
                  AND nullif(trim(summary), '') IS NOT NULL) THEN RETURN false; END IF;
        WHEN 'DAILY_COACH', 'WEEKLY_COACH' THEN
            IF EXISTS (SELECT FROM public.ai_coach_snapshot
                WHERE id = debit_row.resource_id AND user_id = owner_id AND status = 'COMPLETED'
                  AND snapshot_type = CASE debit_row.job_kind WHEN 'DAILY_COACH' THEN 'DAILY' ELSE 'WEEKLY' END
                  AND nullif(trim(ai_response_json), '') IS NOT NULL) THEN RETURN false; END IF;
        ELSE RAISE EXCEPTION 'Unknown recovery job kind';
    END CASE;

    IF debit_row.monthly_credits IS NULL OR debit_row.purchased_credits IS NULL THEN
        RAISE EXCEPTION 'Missing immutable debit allocation';
    END IF;
    -- Match FeatureAccessService.isPro, including Java Character.isWhitespace for Stripe IDs.
    IF owner_row.plan = 'PRO' THEN
        IF nullif(btrim(owner_row.stripe_subscription_id,
            U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\1680\2000\2001\2002\2003\2004\2005\2006\2008\2009\200A\2028\2029\205F\3000'), '') IS NULL THEN
            is_pro := nullif(btrim(owner_row.stripe_customer_id,
                U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\1680\2000\2001\2002\2003\2004\2005\2006\2008\2009\200A\2028\2029\205F\3000'), '') IS NULL
                AND (owner_row.pro_until IS NULL OR effective_at < owner_row.pro_until);
        ELSE
            is_pro := owner_row.subscription_status IN ('ACTIVE', 'TRIALING', 'PAST_DUE')
                AND owner_row.current_period_start IS NOT NULL AND owner_row.current_period_end IS NOT NULL
                AND effective_at >= owner_row.current_period_start AND effective_at < owner_row.current_period_end
                AND (owner_row.stripe_cancel_at IS NULL OR effective_at < owner_row.stripe_cancel_at);
        END IF;
    END IF;

    -- Match UsageLimitService.period and anchoredPeriod, including short-month clamping.
    IF is_pro AND effective_at >= owner_row.current_period_start AND effective_at < owner_row.current_period_end THEN
        months_since_anchor := (extract(year FROM effective_at) - extract(year FROM owner_row.current_period_start)) * 12
            + extract(month FROM effective_at) - extract(month FROM owner_row.current_period_start);
        period_start := owner_row.current_period_start + pg_catalog.make_interval(months => months_since_anchor);
        IF effective_at < period_start THEN
            period_start := owner_row.current_period_start + pg_catalog.make_interval(months => months_since_anchor - 1);
        END IF;
    END IF;
    restore_monthly := debit_row.monthly_credits > 0 AND (debit_row.allowance_plan = 'PRO') = is_pro
        AND period_start = debit_row.allowance_start
        AND effective_at >= debit_row.allowance_start AND effective_at < debit_row.allowance_end;

    IF debit_row.purchased_credits > 0 THEN
        UPDATE public.users SET purchased_ai_credits_balance =
            coalesce(purchased_ai_credits_balance, 0) + debit_row.purchased_credits, updated_at = effective_at
        WHERE id = owner_id;
        IF NOT FOUND THEN RAISE EXCEPTION 'Recovery balance update did not find the owner'; END IF;
    END IF;
    message := CASE WHEN debit_row.purchased_credits > 0 OR restore_monthly
        THEN 'AI generation failed. Eligible credits were returned.'
        ELSE 'AI generation failed. The original recurring allowance has expired.' END;
    CASE debit_row.job_kind
        WHEN 'TRADE_REVIEW' THEN
            UPDATE public.ai_trade_reviews SET status = 'FAILED', error_message = message
            WHERE id = debit_row.resource_id AND user_id = owner_id AND status IN ('PENDING', 'PROCESSING');
        WHEN 'TRADE_ANALYSIS' THEN
            UPDATE public.ai_trade_analyses SET status = 'FAILED', error_message = message
            WHERE id = debit_row.resource_id AND user_id = owner_id AND status IN ('PENDING', 'PROCESSING');
        WHEN 'DAILY_COACH', 'WEEKLY_COACH' THEN
            UPDATE public.ai_coach_snapshot SET status = 'FAILED', error_message = message
            WHERE id = debit_row.resource_id AND user_id = owner_id AND status IN ('PENDING', 'PROCESSING')
              AND snapshot_type = CASE debit_row.job_kind WHEN 'DAILY_COACH' THEN 'DAILY' ELSE 'WEEKLY' END;
    END CASE;
    UPDATE public.async_ai_credit_settlement
    SET state = 'REVERSED', settled_at = effective_at, monthly_restored = restore_monthly
    WHERE debit_id = target_debit AND state IN ('QUEUED', 'RUNNING') AND deadline <= effective_at
      AND settled_at IS NULL AND NOT monthly_restored;
    IF NOT FOUND THEN RAISE EXCEPTION 'Recovery settlement update did not find the debit'; END IF;
    RETURN true;
END
$reversal$;

REVOKE ALL ON FUNCTION public.recover_expired_ai_credit(bigint) FROM PUBLIC;
-- ALTER OWNER requires CREATE on the containing schema. Remove it in the same transaction.
GRANT CREATE ON SCHEMA public TO tradepilot_reversal_owner;
ALTER FUNCTION public.recover_expired_ai_credit(bigint) OWNER TO tradepilot_reversal_owner;
REVOKE CREATE ON SCHEMA public FROM tradepilot_reversal_owner;
SET ROLE tradepilot_reversal_owner;
GRANT EXECUTE ON FUNCTION public.recover_expired_ai_credit(bigint) TO tradepilot_settlement_recovery;
RESET ROLE;
REVOKE tradepilot_reversal_owner FROM CURRENT_USER;

DO $membership_final$
DECLARE
    profile text := current_setting('tradepilot.recovery_provider_profile', true);
    expected_creator text := CASE current_setting('tradepilot.recovery_provider_profile', true)
        WHEN 'local-postgres-17' THEN 'synthetic' WHEN 'supabase-managed-pg17' THEN 'postgres' END;
    expected_grantor text := CASE current_setting('tradepilot.recovery_provider_profile', true)
        WHEN 'local-postgres-17' THEN 'postgres' WHEN 'supabase-managed-pg17' THEN 'supabase_admin' END;
    target text;
    total integer;
    matching integer;
BEGIN
    FOREACH target IN ARRAY ARRAY['tradepilot_settlement_recovery', 'tradepilot_reversal_owner'] LOOP
        SELECT count(*), count(*) FILTER (WHERE member_role.rolname = expected_creator
                    AND grantor_role.rolname = expected_grantor AND m.admin_option
                    AND NOT m.inherit_option AND NOT m.set_option)
          INTO total, matching
          FROM pg_auth_members m
          JOIN pg_roles target_role ON target_role.oid = m.roleid
          JOIN pg_roles member_role ON member_role.oid = m.member
          JOIN pg_roles grantor_role ON grantor_role.oid = m.grantor
         WHERE target_role.rolname = target OR member_role.rolname = target;
        IF total <> 1 OR matching <> 1 THEN
            RAISE EXCEPTION 'Unexpected final administrative membership for %', target;
        END IF;
    END LOOP;
END
$membership_final$;

DO $privilege_guard$
BEGIN
    IF EXISTS (
        SELECT FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind IN ('r','p','v','m','f')
          AND (has_table_privilege('tradepilot_settlement_recovery', c.oid,
                    'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
            OR has_any_column_privilege('tradepilot_settlement_recovery', c.oid,
                    'INSERT,UPDATE,REFERENCES'))
    ) OR EXISTS (
        SELECT FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind = 'S'
          AND CASE WHEN c.relkind = 'S'
              THEN has_sequence_privilege('tradepilot_settlement_recovery', c.oid, 'USAGE,SELECT,UPDATE')
              ELSE false END
    ) THEN
        RAISE EXCEPTION 'Recovery login must have no direct public-schema mutation or sequence privileges';
    END IF;
    IF EXISTS (
        SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(p.proacl) a
        WHERE p.oid = 'public.recover_expired_ai_credit(bigint)'::regprocedure
          AND (a.grantee NOT IN ('tradepilot_reversal_owner'::regrole, 'tradepilot_settlement_recovery'::regrole)
              OR (a.grantee = 'tradepilot_settlement_recovery'::regrole AND a.is_grantable))
    ) OR EXISTS (
        SELECT FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind IN ('r','p','v','m','f')
          AND (has_table_privilege('tradepilot_settlement_recovery', c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
            OR has_any_column_privilege('tradepilot_settlement_recovery', c.oid, 'INSERT,UPDATE,REFERENCES'))
    ) OR has_schema_privilege('tradepilot_settlement_recovery', 'public', 'CREATE')
       OR EXISTS (
           SELECT FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
           WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
             AND (CASE WHEN c.relkind = 'S'
                       THEN has_sequence_privilege('tradepilot_settlement_recovery', c.oid, 'USAGE,SELECT,UPDATE')
                       ELSE has_table_privilege('tradepilot_settlement_recovery', c.oid,
                               'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
                            OR (c.relname NOT IN ('async_ai_credit_settlement', 'ai_credit_usage', 'users',
                                  'ai_trade_reviews', 'ai_trade_analyses', 'ai_coach_snapshot', 'flyway_schema_history')
                                AND has_any_column_privilege('tradepilot_settlement_recovery', c.oid,
                                                            'SELECT,INSERT,UPDATE,REFERENCES'))
                   END)
       ) THEN
        RAISE EXCEPTION 'Unexpected effective public schema privileges';
    END IF;
END
$privilege_guard$;
COMMIT;
