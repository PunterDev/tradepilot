package com.tradepilot.billing;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/** One operator-activated sweep on a dedicated PostgreSQL session. */
public final class SettlementRecoveryMain {
    public static final String ACTIVATE = "--recover-expired-settlements";
    static final String ROLE = "tradepilot_settlement_recovery";
    private static final String AUTHORIZATION_QUERY = authorizationQuery();
    private static final int NAMESPACE = 0x54505243;
    private static final int LOCK = 1;

    private SettlementRecoveryMain() {}

    public static void run(Map<String, String> env) {
        try {
            if (!"true".equals(env.get("TRADEPILOT_RECOVERY_ENABLED"))) {
                throw new RecoveryRejected("explicit recovery activation is missing");
            }
            String profileId = env.get("TRADEPILOT_RECOVERY_AUTH_PROFILE");
            if (profileId == null || !profileId.matches("[a-z0-9-]+")) {
                throw new RecoveryRejected("approved recovery authorization profile is required");
            }
            AuthorizationProfile profile = AuthorizationProfile.from(profileId);
            String host = required(env, "TRADEPILOT_RECOVERY_DB_HOST", "[a-zA-Z0-9.-]+");
            String database = required(env, "TRADEPILOT_RECOVERY_DB_NAME", "[a-zA-Z0-9_]+");
            String password = env.get("TRADEPILOT_RECOVERY_DB_PASSWORD");
            if (password == null || password.isBlank()) {
                throw new IllegalArgumentException("Recovery database password is required");
            }
            var props = new Properties();
            props.setProperty("user", ROLE);
            props.setProperty("password", password);
            props.setProperty("sslmode", "verify-full");
            props.setProperty("connectTimeout", "5");
            props.setProperty("loginTimeout", "6");
            props.setProperty("socketTimeout", "5");
            props.setProperty("ApplicationName", "tradepilot-settlement-recovery");
            props.setProperty("options", "-c search_path=pg_catalog,public -c statement_timeout=4000"
                    + " -c lock_timeout=1000 -c transaction_timeout=10000");
            try (var connection = DriverManager.getConnection("jdbc:postgresql://" + host + "/" + database, props)) {
                System.out.println("Settlement recovery sweep committed reversals=" + execute(connection, profile));
            }
        } catch (RuntimeException | SQLException failure) {
            // Driver exception details can include connection configuration.
            String reason = failure instanceof RecoveryRejected rejected ? rejected.getMessage() : "database or runtime failure";
            throw new IllegalStateException("Settlement recovery failed: " + reason
                    + ". Reconcile committed ledger state before restarting.");
        }
    }

    static int execute(Connection connection) {
        return execute(connection, AuthorizationProfile.LOCAL_POSTGRES_17);
    }

    static int execute(Connection connection, AuthorizationProfile profile) {
        var stopping = new AtomicBoolean();
        var stop = new Thread(() -> {
            stopping.set(true);
            try {
                connection.abort(Runnable::run);
            } catch (SQLException ignored) {
                // JVM exit closes the socket even if the driver could not abort it.
            }
        }, "settlement-recovery-stop");
        Runtime.getRuntime().addShutdownHook(stop);
        try {
            return execute(connection, stopping, profile);
        } finally {
            if (!stopping.get()) {
                Runtime.getRuntime().removeShutdownHook(stop);
            }
        }
    }

    private static int execute(Connection connection, AtomicBoolean stopping, AuthorizationProfile profile) {
        // The sweep and each transaction share the same direct, non-reconnecting session.
        var dataSource = new SingleConnectionDataSource(connection, true);
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(4);
        jdbc.execute("set search_path = pg_catalog, public");
        jdbc.execute("set statement_timeout = '4s'");
        jdbc.execute("set lock_timeout = '1s'");
        jdbc.execute("set transaction_timeout = '10s'");
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                select current_user = ? and session_user = current_user
                  and rolcanlogin and not (rolinherit or rolsuper or rolcreaterole or rolcreatedb or rolreplication or rolbypassrls)
                  and not exists (select 1 from pg_class where relowner = pg_roles.oid)
                from pg_roles where rolname = current_user
                """, Boolean.class, ROLE))
                || !expectedAdministrativeMembership(jdbc, "tradepilot_settlement_recovery", profile)
                || !expectedAdministrativeMembership(jdbc, "tradepilot_reversal_owner", profile)) {
            throw new RecoveryRejected("dedicated unprivileged recovery role required");
        }
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                select count(*) = 32 and count(distinct version) = 32 and bool_and(success)
                  and count(*) filter (where version = '030' and checksum = 558482027) = 1
                  and count(*) filter (where version = '031' and checksum = -1052806882) = 1
                  and count(*) filter (where version = '032' and checksum = 1201497073) = 1
                  and count(*) filter (where version ~ '^0(0[1-9]|[12][0-9]|3[0-2])$') = 32
                from public.flyway_schema_history
                """, Boolean.class))) {
            throw new RecoveryRejected("verified V032 schema required");
        }

        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                select not (rolcanlogin or rolinherit or rolsuper or rolcreaterole or rolcreatedb or rolreplication or rolbypassrls)
                  and not exists (select 1 from pg_class where relowner = pg_roles.oid)
                  and not has_schema_privilege(pg_roles.oid, 'public', 'CREATE')
                from pg_roles where rolname = 'tradepilot_reversal_owner'
                """, Boolean.class))
                || !expectedAdministrativeMembership(jdbc, "tradepilot_reversal_owner", profile)) {
            throw new RecoveryRejected("dedicated unprivileged function owner required");
        }
        requireAuthorization(jdbc, profile);
        int pid = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("select pg_try_advisory_lock(?, ?)",
                Boolean.class, NAMESPACE, LOCK))) {
            throw new RecoveryRejected("another recovery owner already exists");
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        Runnable requireOwner = () -> {
            if (stopping.get() || Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0) {
                throw new RecoveryRejected("recovery sweep stopped");
            }
            requireOwnership(jdbc, pid);
        };

        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        tx.setTimeout(10);
        requireOwner.run();
        int reversed = AsyncAiCreditRecovery.recoverSweep(jdbc, requireOwner, debitId ->
                Boolean.TRUE.equals(tx.execute(status -> {
                    requireOwner.run();
                    return jdbc.queryForObject("select public.recover_expired_ai_credit(?)", Boolean.class, debitId);
                })));
        requireOwner.run();
        requireAuthorization(jdbc, profile);
        return reversed;
    }

    private static boolean expectedAdministrativeMembership(JdbcTemplate jdbc, String protectedRole,
                                                              AuthorizationProfile profile) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select count(*) = 1 and bool_and(m.admin_option and not m.inherit_option and not m.set_option
                    and member.rolname = ? and grantor.rolname = ?)
                from pg_roles protected
                left join pg_auth_members m on m.roleid = protected.oid or m.member = protected.oid
                left join pg_roles member on member.oid = m.member
                left join pg_roles grantor on grantor.oid = m.grantor
                where protected.rolname = ?
                """, Boolean.class, profile.creatorRole(), profile.grantorRole(), protectedRole));
    }

    private static void requireAuthorization(JdbcTemplate jdbc, AuthorizationProfile profile) {
        String expected = profile.fingerprint();
        if (!expected.equals(jdbc.queryForObject(AUTHORIZATION_QUERY, String.class))) {
            throw new RecoveryRejected("recovery authorization fingerprint changed");
        }
    }

    enum AuthorizationProfile {
        LOCAL_POSTGRES_17("local-postgres-17", "synthetic", "postgres",
                "033148067c8a9431c9359acea8581bfff1e315bebcfd2009b671883eb12844ce"),
        SUPABASE_MANAGED_PG17("supabase-managed-pg17", "postgres", "supabase_admin",
                "0c03f1e5b0a25d19a0cb78881d025df569e8bca94cfea4bdbdf1b51434481c0d");

        private final String id;
        private final String creatorRole;
        private final String grantorRole;
        private final String fingerprint;

        AuthorizationProfile(String id, String creatorRole, String grantorRole, String fingerprint) {
            this.id = id;
            this.creatorRole = creatorRole;
            this.grantorRole = grantorRole;
            this.fingerprint = fingerprint;
        }

        String creatorRole() { return creatorRole; }
        String grantorRole() { return grantorRole; }
        String fingerprint() { return fingerprint; }

        static AuthorizationProfile from(String id) {
            for (var profile : values()) {
                if (profile.id.equals(id)) return profile;
            }
            throw new RecoveryRejected("unapproved recovery authorization profile");
        }
    }

    private static String authorizationQuery() {
        try (var stream = SettlementRecoveryMain.class.getResourceAsStream("/settlement-recovery-authorization-fingerprint.sql")) {
            if (stream == null) {
                throw new IllegalStateException("Recovery authorization query is missing");
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Recovery authorization query is unavailable", ex);
        }
    }

    static void requireOwnership(JdbcTemplate jdbc, int pid) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                select pg_backend_pid() = ? and exists (
                  select 1 from pg_locks where pid = pg_backend_pid() and locktype = 'advisory'
                    and mode = 'ExclusiveLock' and granted and classid = ?::oid and objid = ?::oid and objsubid = 2)
                """, Boolean.class, pid, NAMESPACE, LOCK))) {
            throw new RecoveryRejected("settlement recovery lost database ownership");
        }
    }

    private static final class RecoveryRejected extends IllegalStateException {
        RecoveryRejected(String message) {
            super(message);
        }
    }

    private static String required(Map<String, String> env, String name, String format) {
        String value = env.get(name);
        if (value == null || !value.matches(format)) {
            throw new IllegalArgumentException("Invalid " + name);
        }
        return value;
    }
}
