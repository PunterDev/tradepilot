package com.tradepilot.billing;

public class PlanLimitExceededException extends RuntimeException {
    private final String code;
    private final boolean upgradeRequired;

    public PlanLimitExceededException(String message) {
        this("PLAN_LIMIT_EXCEEDED", message, true);
    }

    static PlanLimitExceededException pending(String message) {
        return new PlanLimitExceededException("CHECKOUT_PENDING", message, false);
    }

    static PlanLimitExceededException manualGrant() {
        return new PlanLimitExceededException("MANUAL_PRO_MANAGED",
                "Your Pro access is managed separately. Please contact support for billing or additional credits.", false);
    }

    private PlanLimitExceededException(String code, String message, boolean upgradeRequired) {
        super(message);
        this.code = code;
        this.upgradeRequired = upgradeRequired;
    }

    @java.lang.SuppressWarnings("all")
    public String getCode() {
        return this.code;
    }

    @java.lang.SuppressWarnings("all")
    public boolean isUpgradeRequired() {
        return this.upgradeRequired;
    }
}
