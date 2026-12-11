package com.tradepilot.billing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "TRADEPILOT_RECOVERY_FIXTURE", matches = "disposable-postgres-17\\.(6|11)")
class SettlementRecoveryPostgresTests {
    private static final String URL = "jdbc:postgresql://127.0.0.1:5432/recovery?sslmode=disable"
            + "&connectTimeout=3&socketTimeout=5";
    private static final String PASSWORD = "synthetic-rehearsal-only";
    private final JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(URL, "synthetic", PASSWORD));

    private boolean fixtureVerified;

    @BeforeEach
    void verifyFixture() {
        assertThat(admin.queryForObject("""
                select current_database() = 'recovery' and current_user = 'synthetic'
                  and inet_server_addr() = '127.0.0.1'::inet and current_setting('server_version_num') in ('170006', '170011')
                """, Boolean.class)).isTrue();
        fixtureVerified = true;
    }

    @AfterEach
    void clearFixtures() {
        if (!fixtureVerified) {
            return;
        }
        admin.update("delete from ai_credit_usage where user_id in (select id from users where email like 'q6b-recovery-%@example.invalid')");
        admin.update("delete from users where email like 'q6b-recovery-%@example.invalid'");
    }

    @Test
    void eligibleRowsAreVisibleAndCommittedExactlyOnceAcrossOwners() throws Exception {
        var purchased = seed("purchased", "RUNNING", true, false);
        var monthly = seed("monthly", "QUEUED", true, false, 1, 0);
        var usable = seed("usable", "QUEUED", true, true);
        var future = seed("future", "QUEUED", false, false);
        var terminal = seed("terminal", "SUCCEEDED", true, true);
        long unrelated = user("unrelated");
        var prior = List.of(purchased, monthly, usable, future, terminal);
        var deadlines = prior.stream().map(this::deadline).toList();
        var allocations = prior.stream().map(this::debit).toList();
        try (var role = connectRole()) {
            var jdbc = jdbc(role);
            assertThat(jdbc.queryForList("select debit_id from async_ai_credit_settlement order by debit_id", Long.class))
                    .containsExactly(purchased.debit(), monthly.debit(), usable.debit());
            assertThatThrownBy(() -> jdbc.queryForList("select id from users where id = ?", Long.class, unrelated))
                    .rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update users set purchased_ai_credits_balance = 8 where id = ?", unrelated))
                    .rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.queryForList("select password_hash from users")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.queryForList("select id from trades")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update ai_credit_usage set user_id = ?", unrelated)).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update ai_credit_usage set purchased_credits = 9")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update ai_credit_usage set credits = 9")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update users set purchased_ai_credits_balance = purchased_ai_credits_balance + 50 where id = ?", purchased.user()))
                    .rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update async_ai_credit_settlement set state = 'REVERSED' where debit_id = ?", purchased.debit()))
                    .rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update async_ai_credit_settlement set monthly_restored = true where debit_id = ?", purchased.debit()))
                    .rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update async_ai_credit_settlement set deadline = now()")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.execute("set role postgres")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.execute("set role tradepilot_reversal_owner")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.execute("create role q6b_recovery_invalid")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.update("update async_ai_credit_settlement set state = 'QUEUED' where debit_id = ?",
                    terminal.debit())).rootCause().hasMessageContaining("permission denied");
            assertThat(SettlementRecoveryMain.execute(role)).isEqualTo(2);
        }
        try (var role = connectRole()) {
            assertThat(SettlementRecoveryMain.execute(role)).isZero();
        }
        assertThat(prior.stream().map(this::deadline).toList()).isEqualTo(deadlines);
        assertThat(prior.stream().map(this::debit).toList()).isEqualTo(allocations);
        assertThat(balance(purchased)).isEqualTo(1);
        assertThat(balance(monthly)).isZero();
        assertThat(admin.queryForObject("select purchased_ai_credits_balance from users where id = ?", Integer.class, unrelated)).isZero();
        assertThat(state(purchased)).isEqualTo("REVERSED");
        assertThat(state(monthly)).isEqualTo("REVERSED");
        assertThat(balance(purchased)).isEqualTo(1);
        assertThat(admin.queryForObject("select monthly_restored from async_ai_credit_settlement where debit_id = ?",
                Boolean.class, monthly.debit())).isTrue();
        assertThat(state(usable)).isEqualTo("QUEUED");
        assertThat(state(future)).isEqualTo("QUEUED");
        assertThat(state(terminal)).isEqualTo("SUCCEEDED");
        assertThat(resultStatus(purchased)).isEqualTo("FAILED");
        assertThat(resultStatus(usable)).isEqualTo("COMPLETED");
    }

    @Test
    void sweepAdvancesPastFiftyDueRowsWithUsableResults() throws Exception {
        for (int i = 0; i < 50; i++) {
            seed("usable-prefix-" + i, "QUEUED", true, true);
        }
        var eligible = seed("eligible-tail", "QUEUED", true, false);
        try (var role = connectRole()) {
            assertThat(SettlementRecoveryMain.execute(role)).isEqualTo(1);
        }
        assertThat(state(eligible)).isEqualTo("REVERSED");
        assertThat(balance(eligible)).isEqualTo(1);
    }

    @Test
    void storedAllowanceAndDebitRulesMatchAllSupportedRecoveryJobKinds() throws Exception {
        var cases = List.of("TRADE_REVIEW", "TRADE_ANALYSIS", "DAILY_COACH", "WEEKLY_COACH");
        var fixtures = cases.stream().map(kind -> seedKind(kind.toLowerCase(), kind)).toList();
        var originalPurchasedAllocations = fixtures.stream().collect(java.util.stream.Collectors.toMap(
                Fixture::debit, fixture -> ((Number) debit(fixture).get("purchased_credits")).intValue()));
        try (var role = connectRole()) {
            assertThat(SettlementRecoveryMain.execute(role)).isEqualTo(cases.size());
        }
        for (var fixture : fixtures) {
            assertThat(state(fixture)).as("job kind must reach a terminal reversal").isEqualTo("REVERSED");
            assertThat(admin.queryForObject("select monthly_restored from async_ai_credit_settlement where debit_id=?", Boolean.class, fixture.debit()))
                    .as("Java allowance-window rules must match SQL for %s", fixture).isTrue();
            assertThat(balance(fixture)).isEqualTo(originalPurchasedAllocations.get(fixture.debit()));
            assertThat(admin.queryForObject("select credits::bigint = monthly_credits::bigint + purchased_credits::bigint from ai_credit_usage where id=?", Boolean.class, fixture.debit())).isTrue();
        }
    }

    @Test
    void missingGrantAndPolicyAndIncorrectRoleFailBeforeWriting() throws Exception {
        var due = seed("denials", "QUEUED", true, false);
        admin.execute("revoke select (summary) on ai_trade_reviews from tradepilot_reversal_owner");
        try (var connection = connectRole()) {
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(connection)).hasMessageContaining("fingerprint");
        } finally {
            admin.execute("grant select (summary) on ai_trade_reviews to tradepilot_reversal_owner");
        }
        admin.execute("drop policy recovery_select on async_ai_credit_settlement");
        try (var connection = connectRole()) {
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(connection)).hasMessageContaining("fingerprint");
        } finally {
            admin.execute("""
                    create policy recovery_select on async_ai_credit_settlement
                    for select to tradepilot_reversal_owner
                    using ((state in ('QUEUED', 'RUNNING') AND deadline <= (transaction_timestamp() AT TIME ZONE 'UTC'))
                        OR (state = 'REVERSED' AND settled_at = (transaction_timestamp() AT TIME ZONE 'UTC')))
                    """);
        }
        admin.execute("alter role " + SettlementRecoveryMain.ROLE + " inherit");
        try (var connection = connectRole()) {
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(connection)).hasMessageContaining("unprivileged");
        } finally {
            admin.execute("alter role " + SettlementRecoveryMain.ROLE + " noinherit");
        }
        assertThat(state(due)).isEqualTo("QUEUED");
        assertThat(balance(due)).isZero();
    }

    @Test
    void competingExecutorCannotWriteAndRestartRemainsIdempotent() throws Exception {
        var due = seed("contender", "RUNNING", true, false);
        try (var first = connectRole(); var contender = connectRole()) {
            jdbc(first).execute("select pg_advisory_lock(1414550083, 1)");
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(contender)).hasMessageContaining("already exists");
            assertThat(state(due)).isEqualTo("RUNNING");
            jdbc(first).execute("select pg_advisory_unlock(1414550083, 1)");
            assertThat(SettlementRecoveryMain.execute(contender)).isEqualTo(1);
        }
        try (var restarted = connectRole()) {
            assertThat(SettlementRecoveryMain.execute(restarted)).isZero();
        }
        assertThat(balance(due)).isEqualTo(1);
    }

    @Test
    void lostOwnershipAndConnectionLossFailBeforeFinancialWrite() throws Exception {
        var due = seed("interrupted", "RUNNING", true, false);
        try (var first = connectRole()) {
            var stale = intercept(first, sql -> sql.contains("recover_expired_ai_credit"),
                    () -> { try (var statement = first.createStatement()) { statement.execute("select pg_advisory_unlock_all()"); } });
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(stale)).rootCause().hasMessageContaining("does not own the advisory lock");
        }
        assertThat(state(due)).isEqualTo("RUNNING");
        assertThat(balance(due)).isZero();
        assertThat(resultStatus(due)).isEqualTo("PENDING");
        try (var first = connectRole()) {
            int pid = jdbc(first).queryForObject("select pg_backend_pid()", Integer.class);
            var disconnected = intercept(first, sql -> sql.contains("recover_expired_ai_credit"), () ->
                    assertThat(admin.queryForObject("select pg_terminate_backend(?, 5000)", Boolean.class, pid)).isTrue());
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(disconnected)).isInstanceOf(RuntimeException.class);
        }
        assertThat(state(due)).isEqualTo("RUNNING");
        assertThat(balance(due)).isZero();
        assertThat(resultStatus(due)).isEqualTo("PENDING");
        try (var restarted = connectRole()) {
            assertThat(SettlementRecoveryMain.execute(restarted)).isEqualTo(1);
        }
        assertThat(balance(due)).isEqualTo(1);
    }

    @Test
    void startupRequiresExplicitActivationBeforeDatabaseAccess() {
        assertThatThrownBy(() -> SettlementRecoveryMain.run(Map.of())).hasMessageContaining("explicit recovery activation");
    }

    @Test
    void providerAuthorizationProfilesAreExplicitAndClosed() throws Exception {
        assertThat(SettlementRecoveryMain.AuthorizationProfile.from("local-postgres-17"))
                .isEqualTo(SettlementRecoveryMain.AuthorizationProfile.LOCAL_POSTGRES_17);
        assertThat(SettlementRecoveryMain.AuthorizationProfile.from("supabase-managed-pg17"))
                .isEqualTo(SettlementRecoveryMain.AuthorizationProfile.SUPABASE_MANAGED_PG17);
        assertThatThrownBy(() -> SettlementRecoveryMain.AuthorizationProfile.from("unknown-provider"))
                .hasMessageContaining("unapproved recovery authorization profile");
        assertThatThrownBy(() -> SettlementRecoveryMain.run(Map.of("TRADEPILOT_RECOVERY_ENABLED", "true")))
                .hasMessageContaining("approved recovery authorization profile is required");
        try (var role = connectRole()) {
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(role,
                    SettlementRecoveryMain.AuthorizationProfile.SUPABASE_MANAGED_PG17))
                    .hasMessageContaining("unprivileged");
        }
    }

    @Test
    void protectedMainEntrypointConnectsAndRunsWithExplicitProviderProfile() {
        var due = seed("main-entrypoint", "RUNNING", true, false);
        SettlementRecoveryMain.run(Map.of(
                "TRADEPILOT_RECOVERY_ENABLED", "true",
                "TRADEPILOT_RECOVERY_AUTH_PROFILE", "local-postgres-17",
                "TRADEPILOT_RECOVERY_DB_HOST", "localhost",
                "TRADEPILOT_RECOVERY_DB_NAME", "recovery",
                "TRADEPILOT_RECOVERY_DB_PASSWORD", PASSWORD));
        assertThat(state(due)).isEqualTo("REVERSED");
        assertThat(balance(due)).isEqualTo(1);
    }

    @Test
    void extraGrantorAndSetEnabledMembershipsFailClosedBeforeFinancialWrite() throws Exception {
        var due = seed("unexpected-membership", "RUNNING", true, false);
        admin.execute("grant tradepilot_reversal_owner to synthetic with admin false, inherit false, set true");
        try (var role = connectRole()) {
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(role)).hasMessageContaining("unprivileged");
        } finally {
            admin.execute("revoke tradepilot_reversal_owner from synthetic");
        }
        assertThat(state(due)).isEqualTo("RUNNING");
        assertThat(balance(due)).isZero();
    }

    @Test
    void outwardMembershipFromFunctionOwnerFailsClosedBeforeFinancialWrite() throws Exception {
        var due = seed("outward-membership", "RUNNING", true, false);
        admin.execute("create role q6b_unrelated_role nologin");
        admin.execute("grant q6b_unrelated_role to tradepilot_reversal_owner with admin false, inherit false, set false");
        try (var role = connectRole()) {
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(role)).hasMessageContaining("unprivileged");
        } finally {
            admin.execute("revoke q6b_unrelated_role from tradepilot_reversal_owner");
            admin.execute("drop role q6b_unrelated_role");
        }
        assertThat(state(due)).isEqualTo("RUNNING");
        assertThat(balance(due)).isZero();
    }

    @Test
    void reversalFunctionRequiresOwnershipAndAcceptsOnlyAnImmutableDebitId() throws Exception {
        var due = seed("function-boundary", "RUNNING", true, false);
        try (var role = connectRole()) {
            var jdbc = jdbc(role);
            assertThatThrownBy(() -> jdbc.queryForObject("select public.recover_expired_ai_credit(?)", Boolean.class, due.debit()))
                    .rootCause().hasMessageContaining("does not own the advisory lock");
            assertThat(SettlementRecoveryMain.execute(role)).isEqualTo(1);
        }
        assertThat(balance(due)).isEqualTo(1);
        assertThat(state(due)).isEqualTo("REVERSED");
        assertThat(admin.queryForObject("""
                select pg_get_function_identity_arguments(p.oid) = 'target_debit bigint'
                  from pg_proc p join pg_namespace n on n.oid=p.pronamespace
                  where n.nspname='public' and p.proname='recover_expired_ai_credit'
                """, Boolean.class)).isTrue();
    }

    @Test
    void inconsistentStoredDebitAllocationFailsClosedWithoutChangingFinancialState() throws Exception {
        var due = seed("bad-allocation", "RUNNING", true, false);
        admin.update("update ai_credit_usage set credits=50 where id=?", due.debit());
        try (var role = connectRole()) {
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(role)).rootCause().hasMessageContaining("Recovery debit identity or allocation");
        }
        assertThat(balance(due)).isZero();
        assertThat(state(due)).isEqualTo("RUNNING");
        assertThat(resultStatus(due)).isEqualTo("PENDING");
        assertThat(admin.queryForObject("select credits::bigint = monthly_credits::bigint + purchased_credits::bigint from ai_credit_usage where id=?", Boolean.class, due.debit())).isFalse();
    }

    @Test
    void functionCannotRunBeforeStoredDeadline() throws Exception {
        var future = seed("function-before-deadline", "QUEUED", false, false);
        try (var role = connectRole()) {
            var jdbc = jdbc(role);
            jdbc.execute("select pg_advisory_lock(1414550083, 1)");
            assertThat(jdbc.queryForObject("select public.recover_expired_ai_credit(?)", Boolean.class, future.debit())).isFalse();
            jdbc.execute("select pg_advisory_unlock(1414550083, 1)");
        }
        assertThat(balance(future)).isZero();
        assertThat(state(future)).isEqualTo("QUEUED");
    }

    @Test
    void committedReversalWithLostAcknowledgementIsNotRepeatedAfterRestart() throws Exception {
        var due = seed("lost-commit-ack", "RUNNING", true, false);
        try (var connection = connectRole()) {
            var losesAck = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        try {
                            Object result = method.invoke(connection, args);
                            if (method.getName().equals("commit")) {
                                throw new SQLException("synthetic commit acknowledgement loss");
                            }
                            return result;
                        } catch (InvocationTargetException cause) {
                            throw cause.getCause();
                        }
                    });
            assertThatThrownBy(() -> SettlementRecoveryMain.execute(losesAck)).isInstanceOf(RuntimeException.class);
        }
        assertThat(state(due)).isEqualTo("REVERSED");
        assertThat(balance(due)).isEqualTo(1);
        try (var restarted = connectRole()) {
            assertThat(SettlementRecoveryMain.execute(restarted)).isZero();
        }
        assertThat(state(due)).isEqualTo("REVERSED");
        assertThat(balance(due)).isEqualTo(1);
    }

    @Test
    void lateNormalCompletionWinsWhileRecoveryWaitsForTheOwnerLock() throws Exception {
        var due = seed("late-completion", "RUNNING", true, false);
        var ownerLock = DriverManager.getConnection(URL, "synthetic", PASSWORD);
        ownerLock.setAutoCommit(false);
        ownerLock.prepareStatement("select id from users where id = " + due.user() + " for update").executeQuery().close();
        var pool = Executors.newSingleThreadExecutor();
        var started = new CountDownLatch(1);
        try (var recovery = connectRole()) {
            var attempt = pool.submit(() -> {
                started.countDown();
                return SettlementRecoveryMain.execute(recovery);
            });
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            int blocker = jdbc(ownerLock).queryForObject("select pg_backend_pid()", Integer.class);
            boolean blocked = false;
            while (System.nanoTime() < deadline) {
                blocked = Boolean.TRUE.equals(admin.queryForObject("""
                        select exists(select 1 from pg_stat_activity a where a.usename = 'tradepilot_settlement_recovery'
                          and a.wait_event_type = 'Lock' and ? = any(pg_blocking_pids(a.pid)))
                        """, Boolean.class, blocker));
                if (blocked) break;
                Thread.onSpinWait();
            }
            assertThat(blocked).isTrue();
            admin.update("update ai_trade_reviews set status='COMPLETED', summary='late usable synthetic result' where id=?", due.resource());
            admin.update("update async_ai_credit_settlement set state='SUCCEEDED', settled_at=now() where debit_id=?", due.debit());
            ownerLock.commit();
            assertThat(attempt.get(5, TimeUnit.SECONDS)).isZero();
        } finally {
            if (!ownerLock.isClosed()) ownerLock.close();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(balance(due)).isZero();
        assertThat(state(due)).isEqualTo("SUCCEEDED");
        assertThat(resultStatus(due)).isEqualTo("COMPLETED");
    }

    private long user(String suffix) {
        return admin.queryForObject("""
                insert into users(name,email,password_hash,email_verified,role,plan,analytics_excluded,
                    subscription_status,stripe_cancel_at_period_end,purchased_ai_credits_balance,
                    token_version,created_at,updated_at)
                values ('Synthetic',?,'synthetic',false,'USER','FREE',false,'NONE',false,0,0,now(),now()) returning id
                """, Long.class, "q6b-recovery-" + suffix + "@example.invalid");
    }

    private Fixture seed(String suffix, String state, boolean due, boolean usable) {
        return seed(suffix, state, due, usable, 0, 1);
    }

    private Fixture seed(String suffix, String state, boolean due, boolean usable, int monthly, int purchased) {
        long user = user(suffix);
        long resource = admin.queryForObject("insert into ai_trade_reviews(user_id,status,summary) values (?,?,?) returning id",
                Long.class, user, usable ? "COMPLETED" : "PENDING", usable ? "synthetic result" : null);
        long debit = admin.queryForObject("""
                insert into ai_credit_usage(user_id,feature,credits,monthly_credits,purchased_credits,created_at)
                values (?,'AI_TRADE_REVIEW',1,?,?,now()) returning id
                """, Long.class, user, monthly, purchased);
        admin.update("""
                insert into async_ai_credit_settlement(debit_id,job_kind,resource_id,allowance_plan,allowance_start,
                    allowance_end,state,deadline,settled_at)
                values (?,'TRADE_REVIEW',?,'FREE',date_trunc('month',now() at time zone 'UTC'),
                    date_trunc('month',now() at time zone 'UTC') + interval '1 month',?,
                    case when ? then date_trunc('hour',now()) - interval '1 hour' else now() + interval '1 hour' end,
                    case when ? = 'SUCCEEDED' then now() else null end)
                """, debit, resource, state, due, state);
        return new Fixture(user, resource, debit);
    }

    private Fixture seedKind(String suffix, String kind) {
        long user = user(suffix);
        long account = admin.queryForObject("insert into trading_accounts(user_id,name,prop_firm) values (?, 'Synthetic', 'Fixture') returning id", Long.class, user);
        long trade = admin.queryForObject("""
                insert into trades(user_id,account_id,symbol,market,trade_date,side,session,outcome)
                values (?,?, 'ES','FUTURES',current_date,'BUY','NY','OPEN') returning id
                """, Long.class, user, account);
        String feature = switch (kind) {
            case "TRADE_REVIEW", "TRADE_ANALYSIS" -> "AI_TRADE_REVIEW";
            case "DAILY_COACH" -> "DAILY_COACH";
            case "WEEKLY_COACH" -> "WEEKLY_COACH";
            default -> throw new IllegalArgumentException(kind);
        };
        long resource = switch (kind) {
            case "TRADE_REVIEW" -> admin.queryForObject("insert into ai_trade_reviews(user_id,status) values (?, 'PENDING') returning id", Long.class, user);
            case "TRADE_ANALYSIS" -> admin.queryForObject("insert into ai_trade_analyses(user_id,trade_id,review_version,review_hash,status) values (?,?,'v1','synthetic','PENDING') returning id", Long.class, user, trade);
            case "DAILY_COACH", "WEEKLY_COACH" -> admin.queryForObject("""
                    insert into ai_coach_snapshot(user_id,account_id,snapshot_type,period_start,period_end,status)
                    values (?,?,?,current_date,current_date + 1,'PENDING') returning id
                    """, Long.class, user, account, kind.equals("DAILY_COACH") ? "DAILY" : "WEEKLY");
            default -> throw new IllegalArgumentException(kind);
        };
        int credits = switch (kind) {
            case "TRADE_REVIEW", "TRADE_ANALYSIS" -> 1;
            case "DAILY_COACH" -> 2;
            case "WEEKLY_COACH" -> 4;
            default -> throw new IllegalArgumentException(kind);
        };
        int monthly = 1;
        int purchased = credits - monthly;
        long debit = admin.queryForObject("""
                insert into ai_credit_usage(user_id,feature,credits,monthly_credits,purchased_credits,created_at)
                values (?,?,?,?,?,now()) returning id
                """, Long.class, user, feature, credits, monthly, purchased);
        admin.update("""
                insert into async_ai_credit_settlement(debit_id,job_kind,resource_id,allowance_plan,allowance_start,allowance_end,state,deadline)
                values (?,?,?,'FREE',date_trunc('month',now() at time zone 'UTC'),
                        date_trunc('month',now() at time zone 'UTC') + interval '1 month','QUEUED',now() - interval '1 second')
                """, debit, kind, resource);
        return new Fixture(user, resource, debit);
    }

    private LocalDateTime deadline(Fixture fixture) {
        return admin.queryForObject("select deadline from async_ai_credit_settlement where debit_id = ?",
                LocalDateTime.class, fixture.debit());
    }

    private Map<String, Object> debit(Fixture fixture) {
        return admin.queryForMap("select * from ai_credit_usage where id = ?", fixture.debit());
    }

    private String state(Fixture fixture) {
        return admin.queryForObject("select state from async_ai_credit_settlement where debit_id = ?",
                String.class, fixture.debit());
    }

    private String resultStatus(Fixture fixture) {
        return admin.queryForObject("select status from ai_trade_reviews where id = ?", String.class, fixture.resource());
    }

    private int balance(Fixture fixture) {
        return admin.queryForObject("select purchased_ai_credits_balance from users where id = ?",
                Integer.class, fixture.user());
    }

    private Connection connectRole() throws SQLException {
        return DriverManager.getConnection(URL, SettlementRecoveryMain.ROLE, PASSWORD);
    }

    private JdbcTemplate jdbc(Connection connection) {
        return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    }

    private Connection intercept(Connection connection, Predicate<String> operation, Fault fault) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") && args[0] instanceof String sql && operation.test(sql)) {
                        fault.run();
                    }
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException cause) {
                        throw cause.getCause();
                    }
                });
    }

    @FunctionalInterface
    private interface Fault {
        void run() throws Exception;
    }

    private record Fixture(long user, long resource, long debit) {}
}
