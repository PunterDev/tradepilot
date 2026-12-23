package com.tradepilot.service;

import com.tradepilot.analytics.TradeAnalyticsService;
import com.tradepilot.analytics.dto.CalendarSummaryDto;
import com.tradepilot.dto.common.PagedResponse;
import com.tradepilot.dto.trade.TradeFilterRequest;
import com.tradepilot.dto.trade.TradeResponse;
import com.tradepilot.entity.User;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;

@Service
public class CalendarDayService {
    private final JdbcTemplate jdbc;
    private final TradeService trades;
    private final TradeAnalyticsService analytics;

    public CalendarDayService(JdbcTemplate jdbc, TradeService trades, TradeAnalyticsService analytics) {
        this.jdbc = jdbc;
        this.trades = trades;
        this.analytics = analytics;
    }

    public record Day(Long accountId, LocalDate date, String revision, long quantity,
                      List<CalendarSummaryDto> month, PagedResponse<TradeResponse> trades) {}

    // The cursor, aggregate and detail page must all see the very same database snapshot.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Day load(User user, Long accountId, LocalDate date, int page, String revision) {
        if (page < 0 || page > Integer.MAX_VALUE / 100 || (page > 0 && revision == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Open the first calendar page.");
        }
        LocalDate first = date.withDayOfMonth(1);
        var month = analytics.calendarRange(user, accountId, first, first.plusMonths(1).minusDays(1));
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        hash.update((user.getId() + "/" + accountId + "/" + date + "/").getBytes(StandardCharsets.UTF_8));
        // Stream only this owner's selected day. Include account defaults and every persisted
        // trade field, even edits that preserve timestamps, ordering and aggregate P&L.
        long[] quantity = {0};
        jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    select t.*, a.name, a.account_type, a.default_risk_amount
                    from trades t left join trading_accounts a on a.id = t.account_id
                    where t.user_id = ? and t.trade_date = ?
                    """ + (accountId == null ? "" : " and t.account_id = ?") + " order by t.entry_time, t.id");
            statement.setLong(1, user.getId());
            statement.setObject(2, date);
            if (accountId != null) statement.setLong(3, accountId);
            statement.setFetchSize(100);
            return statement;
        }, (RowCallbackHandler) row -> {
            quantity[0] += row.getLong("quantity");
            int columns = row.getMetaData().getColumnCount();
            for (int i = 1; i <= columns; i++) {
                String value = row.getString(i);
                byte[] bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4).putInt(bytes == null ? -1 : bytes.length).array());
                if (bytes != null) hash.update(bytes);
            }
        });
        String current = HexFormat.of().formatHex(hash.digest());
        if (revision != null && !current.equals(revision)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Trading history changed. Refresh this day.");
        }
        TradeFilterRequest filter = new TradeFilterRequest();
        filter.setAccountId(accountId);
        filter.setStartDate(date);
        filter.setEndDate(date);
        return new Day(accountId, date, current, quantity[0], month,
                trades.getTrades(user, filter, page, 100, "tradeDate", "asc"));
    }
}
