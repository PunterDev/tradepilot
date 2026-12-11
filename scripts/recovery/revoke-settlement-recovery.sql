-- First disable login and retire every active session through the approved operator flow.
\set ON_ERROR_STOP on
\if :{?recovery_provider_profile}
\else
    \echo 'recovery_provider_profile is required'
    \quit 3
\endif
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';
SET LOCAL transaction_timeout = '45s';
SELECT set_config('tradepilot.recovery_provider_profile', :'recovery_provider_profile', true);
DO $preflight$
DECLARE
    profile text := current_setting('tradepilot.recovery_provider_profile', true);
    expected_creator text;
    expected_grantor text;
    target text;
    total integer;
    matching integer;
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
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'tradepilot_settlement_recovery' AND NOT rolcanlogin)
       OR EXISTS (SELECT FROM pg_stat_activity WHERE usename = 'tradepilot_settlement_recovery')
    THEN
        RAISE EXCEPTION 'Recovery login must be disabled and all sessions retired';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public' AND p.proname = 'recover_expired_ai_credit'
          AND pg_get_function_identity_arguments(p.oid) = 'target_debit bigint'
          AND p.prosecdef AND p.proowner = 'tradepilot_reversal_owner'::regrole
    ) THEN
        RAISE EXCEPTION 'Expected the narrowly scoped recovery function before revocation';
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
            RAISE EXCEPTION 'Unexpected recovery administrator membership for %', target;
        END IF;
    END LOOP;
    IF EXISTS (
        SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
        CROSS JOIN LATERAL aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) acl
        WHERE n.nspname = 'public' AND p.proname = 'recover_expired_ai_credit'
          AND acl.privilege_type = 'EXECUTE'
          AND acl.grantee NOT IN ('tradepilot_reversal_owner'::regrole,
                                  'tradepilot_settlement_recovery'::regrole, 0)
    ) THEN
        RAISE EXCEPTION 'Unexpected recovery function execution grant';
    END IF;
END
$preflight$;
-- CREATEROLE admins need a temporary SET edge to act as the function owner.
-- Remove it before the transaction commits.
GRANT tradepilot_reversal_owner TO CURRENT_USER
    WITH ADMIN FALSE, INHERIT FALSE, SET TRUE;
SET ROLE tradepilot_reversal_owner;
REVOKE ALL PRIVILEGES ON FUNCTION public.recover_expired_ai_credit(bigint)
    FROM PUBLIC, tradepilot_settlement_recovery;
DROP FUNCTION public.recover_expired_ai_credit(bigint);
RESET ROLE;
REVOKE tradepilot_reversal_owner FROM CURRENT_USER;
REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA public FROM tradepilot_settlement_recovery;
REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public FROM tradepilot_settlement_recovery;
DROP POLICY recovery_discovery ON public.async_ai_credit_settlement;
REVOKE SELECT (debit_id, state, deadline)
    ON public.async_ai_credit_settlement FROM tradepilot_settlement_recovery;
DROP POLICY recovery_select ON public.async_ai_credit_settlement;
DROP POLICY recovery_update ON public.async_ai_credit_settlement;
REVOKE UPDATE (state, settled_at, monthly_restored)
    ON public.async_ai_credit_settlement FROM tradepilot_reversal_owner;
REVOKE SELECT (debit_id, job_kind, resource_id, allowance_plan, allowance_start, allowance_end, state, deadline, settled_at, monthly_restored)
    ON public.async_ai_credit_settlement FROM tradepilot_reversal_owner;
DROP POLICY recovery_select ON public.ai_credit_usage;
REVOKE SELECT (id, user_id, feature, credits, monthly_credits, purchased_credits)
    ON public.ai_credit_usage FROM tradepilot_reversal_owner;
DROP POLICY recovery_select ON public.users;
DROP POLICY recovery_update ON public.users;
REVOKE UPDATE (purchased_ai_credits_balance, updated_at)
    ON public.users FROM tradepilot_reversal_owner;
REVOKE SELECT (id, plan, subscription_status, current_period_start, current_period_end, stripe_customer_id, stripe_subscription_id, stripe_cancel_at, pro_until, purchased_ai_credits_balance)
    ON public.users FROM tradepilot_reversal_owner;
DROP POLICY recovery_select ON public.ai_trade_reviews;
DROP POLICY recovery_update ON public.ai_trade_reviews;
REVOKE UPDATE (status, error_message)
    ON public.ai_trade_reviews FROM tradepilot_reversal_owner;
REVOKE SELECT (id, user_id, status, summary)
    ON public.ai_trade_reviews FROM tradepilot_reversal_owner;
DROP POLICY recovery_select ON public.ai_trade_analyses;
DROP POLICY recovery_update ON public.ai_trade_analyses;
REVOKE UPDATE (status, error_message)
    ON public.ai_trade_analyses FROM tradepilot_reversal_owner;
REVOKE SELECT (id, user_id, status, summary)
    ON public.ai_trade_analyses FROM tradepilot_reversal_owner;
DROP POLICY recovery_select ON public.ai_coach_snapshot;
DROP POLICY recovery_update ON public.ai_coach_snapshot;
REVOKE UPDATE (status, error_message)
    ON public.ai_coach_snapshot FROM tradepilot_reversal_owner;
REVOKE SELECT (id, user_id, status, snapshot_type, ai_response_json)
    ON public.ai_coach_snapshot FROM tradepilot_reversal_owner;
DROP POLICY recovery_select ON public.flyway_schema_history;
REVOKE SELECT (version, checksum, success)
    ON public.flyway_schema_history FROM tradepilot_settlement_recovery;
REVOKE USAGE ON SCHEMA public FROM tradepilot_reversal_owner;
REVOKE USAGE ON SCHEMA public FROM tradepilot_settlement_recovery;
DROP ROLE tradepilot_reversal_owner;
DROP ROLE tradepilot_settlement_recovery;
COMMIT;
