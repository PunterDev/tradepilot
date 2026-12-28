package com.tradepilot;

import com.tradepilot.billing.PlanLimitExceededException;
import com.tradepilot.dto.trade.TradeJournalRequest;
import com.tradepilot.dto.trade.TradeImportRequest;
import java.util.List;
import com.tradepilot.dto.trade.TradeRequest;
import com.tradepilot.entity.User;
import com.tradepilot.enums.OutcomeType;
import com.tradepilot.enums.SessionType;
import com.tradepilot.enums.SetupType;
import com.tradepilot.importing.TradeCsvImportService;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.service.TradeDetailService;
import com.tradepilot.service.TradeService;
import org.junit.jupiter.api.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.IntSupplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

/** Run explicitly against a disposable, already provisioned local database. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TradeCapacityPostgresIT {
    private ConfigurableApplicationContext context;
    private JdbcTemplate db;
    private TradeCsvImportService csv;
    private TradeService trades;
    private TransactionTemplate tx;
    private final ExecutorService workers = Executors.newFixedThreadPool(2);

    @BeforeAll void start() {
        String url = System.getenv("TP59_DISPOSABLE_JDBC");
        assertThat(url).matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/[a-zA-Z0-9_]+");
        context = new SpringApplicationBuilder(TradePilotApplication.class).profiles("test")
                .properties("JWT_SECRET=" + UUID.randomUUID().toString().replace("-", ""),
                        "app.stripe.webhook-secret=disabled", "app.stripe.secret-key=",
                        "app.stripe.pro-price-id=price_test_monthly", "app.stripe.pro-yearly-price-id=price_test_yearly",
                        "app.frontend-url=https://tradepilot.example", "tradepilot.market-data.provider=disabled")
                .run("--server.port=0", "--server.address=127.0.0.1", "--spring.datasource.url=" + url,
                        "--spring.datasource.username=synthetic", "--spring.datasource.password=" + System.getenv("TP59_PASSWORD"),
                        "--spring.datasource.driver-class-name=org.postgresql.Driver",
                        "--spring.flyway.enabled=false", "--spring.jpa.hibernate.ddl-auto=validate");
        db = context.getBean(JdbcTemplate.class);
        csv = context.getBean(TradeCsvImportService.class);
        trades = context.getBean(TradeService.class);
        tx = context.getBean(TransactionTemplate.class);
    }

    @AfterAll void stop() {
        workers.shutdownNow();
        if (context != null) context.close();
    }

    private record Customer(User owner, long account) {}

    private Customer customer(int count) {
        long id = db.queryForObject("""
                insert into users(name,email,password_hash,email_verified,role,plan,subscription_status,created_at,updated_at)
                values ('Synthetic',?,'disabled',true,'USER','FREE','NONE',now(),now()) returning id
                """, Long.class, UUID.randomUUID() + "@example.invalid");
        Customer c = account(context.getBean(UserRepository.class).findById(id).orElseThrow());
        if (count > 0) assertThat(save(c, range(count))).isEqualTo(count);
        return c;
    }

    private Customer account(User u) {
        return new Customer(u, db.queryForObject("""
                insert into trading_accounts(user_id,name,prop_firm,account_type,status,starting_balance,created_at)
                values (?,?,'TOPSTEP','PERSONAL','ACTIVE',50000,now()) returning id
                """, Long.class, u.getId(), UUID.randomUUID().toString()));
    }

    private int[] range(int n) { return IntStream.range(0, n).toArray(); }

    private MockMultipartFile file(int... ids) {
        var text = new StringBuilder("Symbol,Qty,Buy Price,Sell Price,PnL,Bought Timestamp,Sold Timestamp,Duration\n");
        for (int id : ids) {
            text.append("MESU6,1,").append(5000 + id).append(",").append(5010 + id)
                    .append(",$50.00,6/16/2026 9:30:00 AM,6/16/2026 9:45:00 AM,15m\n");
        }
        return new MockMultipartFile("file", "batch.csv", "text/csv", text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private int save(Customer c, int... ids) {
        var result = csv.save(c.owner, c.account, file(ids));
        assertThat(result.preview().duplicateTrades() + result.savedCount()).isEqualTo(ids.length);
        return result.savedCount();
    }

    private void check(Customer c, int count) {
        assertThat(db.queryForObject("select count(*) from trades where user_id=?", Integer.class, c.owner.getId())).isEqualTo(count);
        assertThat(db.queryForObject("select coalesce(sum(pnl_amount),0) from trades where user_id=?", BigDecimal.class,
                c.owner.getId())).isEqualByComparingTo(BigDecimal.valueOf(50L * count));
    }

    @Test void overlap() {
        Customer c = customer(99);
        assertThat(save(c, 0, 1, 2, 3, 99)).isOne();
        check(c, 100);
        assertThat(save(c, range(100))).isZero();
        check(c, 100);
    }

    @Test void limitsAndReplays() {
        Customer c = customer(0);
        assertThatThrownBy(() -> save(c, range(101))).isInstanceOf(PlanLimitExceededException.class);
        check(c, 0);
        assertThat(save(c, range(100))).isEqualTo(100);
        assertThat(save(c, 0, 0, 1)).isZero();
        assertThatThrownBy(() -> save(c, 100)).isInstanceOf(PlanLimitExceededException.class);
        assertThatThrownBy(() -> save(c, 0, 100)).isInstanceOf(PlanLimitExceededException.class);
        for (String input : new String[]{"", "broken\n1"}) {
            assertThatThrownBy(() -> csv.save(c.owner, c.account, new MockMultipartFile("file", input.getBytes())))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        check(c, 100);
        db.update("update users set plan='PRO' where id=?", c.owner.getId());
        assertThat(save(c, 100, 101)).isEqualTo(2);
        assertThat(save(c, 100, 101)).isZero();
        db.update("update users set plan='FREE' where id=?", c.owner.getId());
        assertThat(save(c, 101)).isZero();
        assertThatThrownBy(() -> save(c, 102)).isInstanceOf(PlanLimitExceededException.class);
        check(c, 102);
    }

    @Test void rollbackAndStalePreview() {
        Customer c = customer(99);
        assertThat(csv.preview(c.owner, c.account, file(1, 1, 99, 99)).duplicateTrades()).isEqualTo(3);
        check(c, 99);
        assertThatThrownBy(() -> save(c, 99, 100)).isInstanceOf(PlanLimitExceededException.class);
        assertThatThrownBy(() -> save(c, 0, 1, 2, 3, 99, 100)).isInstanceOf(PlanLimitExceededException.class)
                .hasMessageContaining("Already stored: 4").hasMessageContaining("New trades: 2");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            assertThat(save(c, 99)).isOne();
            check(c, 100);
            throw new IllegalStateException("force rollback");
        })).hasMessage("force rollback");
        check(c, 99);
        assertThat(save(c, 1, 1, 99, 99)).isOne();
        assertThat(save(c, 1, 1, 99, 99)).isZero();
        check(c, 100);
    }

    @Test void independentOwnersAndAccounts() throws Exception {
        Customer a = customer(98), b = customer(99), other = account(a.owner);
        assertThatThrownBy(() -> csv.save(a.owner, b.account, file(1))).isInstanceOf(IllegalArgumentException.class);
        assertThat(save(other, 1)).isOne();
        csv.preview(a.owner, a.account, file(100));
        tx.executeWithoutResult(status -> {
            trades.lockForTradeWrite(a.owner);
            try {
                assertThat(workers.submit(() -> save(b, 99)).get(15, TimeUnit.SECONDS)).isOne();
            } catch (Exception e) { throw new AssertionError(e); }
            assertThat(save(other, 2)).isOne();
        });
        assertThatThrownBy(() -> save(a, 100)).isInstanceOf(PlanLimitExceededException.class);
        check(a, 100);
        check(b, 100);
    }

    private int manual(Customer c) {
        var r = new TradeRequest();
        r.setSymbol("MES");
        r.setMarket("FUTURES");
        r.setTradeDate(LocalDate.of(2026, 6, 16));
        r.setSide("LONG");
        r.setOutcome(OutcomeType.WIN);
        r.setSetup(SetupType.OTHER);
        r.setSession(SessionType.NY_AM);
        r.setQuantity(1);
        r.setPnlAmount(BigDecimal.valueOf(50));
        trades.createTrade(c.owner, r);
        return 1;
    }

    private Future<Integer> startWriter(CyclicBarrier gate, IntSupplier operation) {
        return workers.submit(() -> {
            try {
                return tx.execute(status -> {
                    db.queryForObject("select txid_current()", Long.class);
                    try { gate.await(10, TimeUnit.SECONDS); }
                    catch (Exception e) { throw new AssertionError(e); }
                    return operation.getAsInt();
                });
            } catch (PlanLimitExceededException denied) { return -1; }
        });
    }

    private void race(String scenario, Customer c, IntSupplier left, IntSupplier right, int expected, int... outcomes)
            throws Exception {
        var gate = new CyclicBarrier(2);
        var a = startWriter(gate, left);
        var b = startWriter(gate, right);
        int x = a.get(30, TimeUnit.SECONDS), y = b.get(30, TimeUnit.SECONDS);
        assertThat(new int[]{x, y}).containsExactlyInAnyOrder(outcomes);
        check(c, expected);
        System.out.printf("CAPACITY,%s,%d,%d,%d,%d%n", scenario, x, y, expected, 50 * expected);
    }

    @RepeatedTest(3) void contention() throws Exception {
        Customer a = customer(99), b = customer(99), c = customer(95);
        Customer d = customer(99), second = account(d.owner), e = customer(99), g = customer(99);
        race("A", a, () -> save(a, 100), () -> save(a, 101), 100, 1, -1);
        race("B", b, () -> save(b, 99), () -> save(b, 99), 100, 1, 0);
        race("C", c, () -> save(c, 95, 96, 97, 98), () -> save(c, 99, 100, 101, 102), 99, 4, -1);
        race("D", d, () -> save(d, 100), () -> save(second, 100), 100, 1, -1);
        race("E", e, () -> save(e, 0), () -> save(e, 99), 100, 0, 1);
        race("G", g, () -> manual(g), () -> save(g, 99), 100, 1, -1);
        assertThatThrownBy(() -> manual(g)).isInstanceOf(PlanLimitExceededException.class);
    }

    private TradeImportRequest direct(long account, String key) {
        LocalDate day = LocalDate.of(2026, 6, 16);
        return new TradeImportRequest(account, "direct.csv", key, "MES", "FUTURES", day,
                day.atTime(9, 30), day.atTime(9, 45), "LONG", SetupType.ORB, SessionType.NY_AM,
                BigDecimal.valueOf(5000), BigDecimal.valueOf(5010), 1, BigDecimal.valueOf(50),
                BigDecimal.ONE, OutcomeType.WIN, null, null, null);
    }

    @Test void identityIsNotAnEconomicFingerprint() {
        Customer c = customer(98), other = account(c.owner);
        var a = direct(c.account, "broker-A");
        var b = direct(c.account, "broker-B");
        assertThatThrownBy(() -> trades.importTrades(c.owner, List.of(a, direct(other.account, "broker-B"))))
                .isInstanceOf(IllegalArgumentException.class);
        check(c, 98);
        assertThat(trades.importTrades(c.owner, List.of(a, a, b))).hasSize(2);
        assertThat(trades.importTrades(c.owner, List.of(a, b))).isEmpty();
        check(c, 100);
    }

    @Test void manualConsumesLastSpace() {
        Customer c = customer(99);
        assertThat(manual(c)).isOne();
        assertThatThrownBy(() -> save(c, 99)).isInstanceOf(PlanLimitExceededException.class);
        check(c, 100);
    }

    @Test void journalRoundTrip() {
        Customer c = customer(1);
        var detail = context.getBean(TradeDetailService.class);
        long id = db.queryForObject("select id from trades where user_id=?", Long.class, c.owner.getId());
        for (String key : new String[]{"RECLAIM", "RECLAIM", "COUNTER_TREND", "COUNTER_TREND", "ORB", null, "COUNTER_TREND"}) {
            String revision = detail.getTradeDetail(c.owner, id).getJournalRevision();
            var edit = new TradeJournalRequest(key, 4, "Calm", UUID.randomUUID().toString());
            trades.updateTradeJournal(c.owner, id, edit, revision);
            assertThatThrownBy(() -> trades.updateTradeJournal(c.owner, id, edit, revision))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            var row = db.queryForMap("select setup,notes,emotion,confidence from trades where id=?", id);
            assertThat(row.get("setup")).isEqualTo(key);
            assertThat(row.get("notes")).isEqualTo(edit.notes());
            assertThat(row.get("emotion")).isEqualTo("Calm");
            assertThat(row.get("confidence")).isEqualTo(4);
        }
        assertThat(save(c, 0)).isZero();
        check(c, 1);
    }
}
