-- Run as the dedicated login with search_path = pg_catalog, public.
WITH relations AS (
    SELECT c.oid, c.relname, c.relkind, c.relrowsecurity, c.relforcerowsecurity, c.relowner
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
), protected AS (
    SELECT * FROM relations WHERE relname IN ('async_ai_credit_settlement', 'ai_credit_usage',
        'users', 'ai_trade_reviews', 'ai_trade_analyses', 'ai_coach_snapshot', 'flyway_schema_history')
), principals AS (
    SELECT oid, rolname FROM pg_roles WHERE rolname IN ('tradepilot_settlement_recovery', 'tradepilot_reversal_owner')
), reversal AS (
    SELECT p.* FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public' AND p.proname = 'recover_expired_ai_credit'
), evidence AS (
    SELECT jsonb_build_array('schema', rolname, has_schema_privilege(oid, 'public', 'USAGE'),
        has_schema_privilege(oid, 'public', 'CREATE'))::text AS item FROM principals
    UNION ALL
    SELECT jsonb_build_array('function', proowner::regrole::text, pg_get_function_identity_arguments(oid),
        prorettype::regtype::text, prokind, prosecdef, provolatile, proconfig, prosrc)::text FROM reversal
    UNION ALL
    SELECT jsonb_build_array('function ACL', CASE WHEN acl.grantee = 0 THEN 'PUBLIC'
        ELSE acl.grantee::regrole::text END, acl.privilege_type, acl.is_grantable)::text
        FROM reversal CROSS JOIN LATERAL aclexplode(coalesce(proacl, acldefault('f', proowner))) acl
    UNION ALL
    SELECT jsonb_build_array('table', relname, relkind, relrowsecurity, relforcerowsecurity)::text FROM protected
    UNION ALL
    SELECT jsonb_build_array('policy', tablename, policyname, permissive, cmd, roles, qual, with_check)::text
      FROM pg_policies WHERE schemaname = 'public' AND tablename IN (SELECT relname FROM protected)
    UNION ALL
    SELECT jsonb_build_array('relation privilege', rolname, relname, privilege)::text
      FROM relations CROSS JOIN principals CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE',
        'REFERENCES','TRIGGER','MAINTAIN']) privilege
      WHERE CASE WHEN relkind = 'S' THEN false ELSE has_table_privilege(principals.oid, relations.oid, privilege) END
    UNION ALL
    SELECT jsonb_build_array('sequence privilege', rolname, relname, privilege)::text
      FROM relations CROSS JOIN principals CROSS JOIN unnest(ARRAY['USAGE','SELECT','UPDATE']) privilege
      WHERE CASE WHEN relkind = 'S' THEN has_sequence_privilege(principals.oid, relations.oid, privilege) ELSE false END
    UNION ALL
    SELECT jsonb_build_array('column privilege', rolname, relname, a.attname, privilege)::text
      FROM relations JOIN pg_attribute a ON a.attrelid = relations.oid
      CROSS JOIN principals CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','REFERENCES']) privilege
      WHERE a.attnum > 0 AND NOT a.attisdropped
        AND CASE WHEN relkind = 'S' THEN false ELSE has_column_privilege(principals.oid, relations.oid, a.attnum, privilege) END
    UNION ALL
    SELECT jsonb_build_array('membership', roleid::regrole::text, member::regrole::text,
        grantor::regrole::text, admin_option, inherit_option, set_option)::text
      FROM pg_auth_members
      WHERE roleid IN (SELECT oid FROM principals) OR member IN (SELECT oid FROM principals)
)
SELECT encode(sha256(convert_to(string_agg(item, E'\n' ORDER BY item COLLATE "C"), 'UTF8')), 'hex')
FROM evidence
