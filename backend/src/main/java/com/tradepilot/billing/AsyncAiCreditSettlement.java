package com.tradepilot.billing;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "async_ai_credit_settlement")
class AsyncAiCreditSettlement {
    enum State { QUEUED, RUNNING, SUCCEEDED, REVERSED }

    @Id
    Long debitId;
    @MapsId
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "debit_id")
    AiCreditUsage debit;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    AsyncAiCreditService.JobKind jobKind;
    @Column(nullable = false)
    long resourceId;
    @Column(nullable = false)
    LocalDateTime allowanceStart;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 8)
    PlanType allowancePlan;
    @Column(nullable = false)
    LocalDateTime allowanceEnd;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    State state;
    @Column(nullable = false)
    LocalDateTime deadline;
    LocalDateTime settledAt;
    @Column(nullable = false)
    boolean monthlyRestored;

    protected AsyncAiCreditSettlement() {}

    AsyncAiCreditSettlement(AiCreditUsage debit, AsyncAiCreditService.JobKind kind, long resourceId,
                            UsageLimitService.Period period, PlanType plan, LocalDateTime deadline) {
        this.debit = debit;
        this.jobKind = kind;
        this.resourceId = resourceId;
        this.allowancePlan = plan;
        this.allowanceStart = period.start();
        this.allowanceEnd = period.end();
        this.state = State.QUEUED;
        this.deadline = deadline;
    }
}
