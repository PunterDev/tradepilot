package com.tradepilot.billing;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static com.tradepilot.billing.AsyncAiCreditService.JobKind;
import static com.tradepilot.billing.AsyncAiCreditSettlement.State;

/** Internal only. Each asynchronous dispatch belongs to the JVM which created its debit.
 * The identifier is for correlation, never proof that the JVM has stopped. */
final class PaidWorkRecovery {
    static final UUID PRODUCER = UUID.randomUUID();
    static final String PREFIX = "async-producer:";
    private final JdbcTemplate jdbc;
    private final UsageLimitService usage;

    PaidWorkRecovery(JdbcTemplate jdbc, UsageLimitService usage) {
        this.jdbc = jdbc;
        this.usage = usage;
    }

    enum Decision {
        NO_DEBIT, OUTSIDE_SCOPE, PENDING, PUBLISHED, FAILED, UNCLAIMABLE, REVERSED, REVIEW
    }

    record Observation(long debit, Long owner, String feature, Integer cost, Integer monthly, Integer purchased,
                       LocalDateTime created, UUID producer, JobKind kind, Long resource, State state,
                       LocalDateTime deadline, LocalDateTime settled, boolean monthlyRestored,
                       String status, boolean output, Decision decision) {}

    // Supplied only after independent confirmation that this exact producer terminated.
    // No scheduler, request or customer input can issue this confirmation.
    record ConfirmedStop(Observation observed, UUID stoppedProducer, String incident) {
        ConfirmedStop {
            if (observed.decision() != Decision.PENDING || incident == null || incident.isBlank()
                    || stoppedProducer == null || !stoppedProducer.equals(observed.producer())
                    || PRODUCER.equals(stoppedProducer)) {
                throw new IllegalArgumentException("A verified stop of the originating process is required");
            }
        }
    }

    // One statement so a concurrent commit cannot mix pre- and post-settlement evidence.
    private static final String SELECT = """
            select c.id, c.user_id, c.feature, c.credits, c.monthly_credits, c.purchased_credits,
                   c.created_at, c.request_id, c.metadata, s.job_kind, s.resource_id, s.state,
                   s.deadline, s.settled_at, s.monthly_restored,
                   coalesce(r.status, a.status, k.status) as job_status,
                   nullif(trim(coalesce(r.summary, a.summary, k.ai_response_json)), '') is not null as output
              from async_ai_credit_settlement s right join ai_credit_usage c on c.id = s.debit_id
              left join ai_trade_reviews r on s.job_kind = 'TRADE_REVIEW'
                    and r.id = s.resource_id and r.user_id = c.user_id
              left join ai_trade_analyses a on s.job_kind = 'TRADE_ANALYSIS'
                    and a.id = s.resource_id and a.user_id = c.user_id
              left join ai_coach_snapshot k on s.job_kind in ('DAILY_COACH','WEEKLY_COACH')
                    and k.id = s.resource_id and k.user_id = c.user_id
                    and k.snapshot_type = case s.job_kind when 'DAILY_COACH' then 'DAILY' else 'WEEKLY' end
            """;

    List<Observation> pendingAfter(long cursor) {
        return jdbc.query(SELECT + """
                where s.state in ('QUEUED','RUNNING') and s.debit_id > ?
                order by s.debit_id limit 50
                """, this::read, cursor);
    }

    Observation inspect(long debit) {
        var rows = jdbc.query(SELECT + " where c.id = ?", this::read, debit);
        return rows.isEmpty() ? new Observation(debit, null, null, null, null, null, null, null,
                null, null, null, null, null, false, null, false, Decision.NO_DEBIT) : rows.get(0);
    }

    private Observation read(java.sql.ResultSet r, int index) throws java.sql.SQLException {
        var kind = r.getString("job_kind") == null ? null : JobKind.valueOf(r.getString("job_kind"));
        var state = kind == null ? null : State.valueOf(r.getString("state"));
        var resource = r.getObject("resource_id", Long.class);
        var cost = r.getObject("credits", Integer.class);
        var monthly = r.getObject("monthly_credits", Integer.class);
        var purchased = r.getObject("purchased_credits", Integer.class);
        var feature = r.getString("feature");
        var status = r.getString("job_status");
        var deadline = r.getObject("deadline", LocalDateTime.class);
        boolean output = r.getBoolean("output");
        var producer = producer(r.getString("metadata"));
        Decision decision;
        if (kind == null) {
            decision = Decision.OUTSIDE_SCOPE;
        } else if (!resource.equals(r.getObject("request_id", Long.class))
                || !usage.featureFor(kind.usageType).name().equals(feature)
                || cost == null || cost != usage.creditsFor(usage.featureFor(kind.usageType))
                || monthly == null || purchased == null || monthly < 0 || purchased < 0
                || (long) monthly + purchased != cost) {
            decision = Decision.REVIEW;
        } else if (state == State.REVERSED) {
            // A later debit may legitimately reuse this resource.
            decision = Decision.REVERSED;
        } else if (state == State.SUCCEEDED) {
            decision = output && "COMPLETED".equals(status) ? Decision.PUBLISHED : Decision.REVIEW;
        } else if (output || status == null) {
            decision = Decision.REVIEW;
        } else if (producer == null) {
            decision = Decision.OUTSIDE_SCOPE;
        } else if ("FAILED".equals(status)) {
            decision = Decision.FAILED;
        } else if (!"PENDING".equals(status) && !"PROCESSING".equals(status)) {
            decision = Decision.REVIEW;
        } else if (state == State.QUEUED && !deadline.isAfter(LocalDateTime.now(java.time.Clock.systemUTC()))) {
            // claim() cannot take this job. A RUNNING worker can still publish past its deadline.
            decision = Decision.UNCLAIMABLE;
        } else {
            decision = Decision.PENDING;
        }
        return new Observation(r.getLong("id"), r.getLong("user_id"), feature, cost, monthly, purchased,
                r.getObject("created_at", LocalDateTime.class), producer, kind, resource, state, deadline,
                r.getObject("settled_at", LocalDateTime.class), r.getBoolean("monthly_restored"), status, output, decision);
    }

    private static UUID producer(String metadata) {
        if (metadata == null || !metadata.contains(PREFIX)) return null;
        try {
            return UUID.fromString(metadata.substring(metadata.lastIndexOf(PREFIX) + PREFIX.length()));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
