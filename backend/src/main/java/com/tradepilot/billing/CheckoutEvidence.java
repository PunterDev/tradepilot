package com.tradepilot.billing;

import com.stripe.model.checkout.Session;
import java.util.Objects;

/** Validate the retrieved session independently of browser return parameters. */
final class CheckoutEvidence {
    private CheckoutEvidence() {}

    static boolean matches(Session s, String id, String customer, Long owner, Long attempt, String product, String price) {
        if (s == null || !id.equals(s.getId()) || !customer.equals(s.getCustomer())
                || !"usd".equalsIgnoreCase(s.getCurrency()) || s.getMetadata() == null
                || !owner.toString().equals(s.getMetadata().get("userId"))) return false;
        String marker = s.getMetadata().get("attemptId");
        if (marker != null && !attempt.toString().equals(marker)) return false;
        var lines = s.getLineItems();
        if (lines == null || !Boolean.FALSE.equals(lines.getHasMore())
                || lines.getData() == null || lines.getData().size() != 1) return false;
        var line = lines.getData().get(0);
        if (line == null || !Long.valueOf(1).equals(line.getQuantity()) || line.getPrice() == null) return false;
        var item = line.getPrice();
        if (!"usd".equalsIgnoreCase(item.getCurrency()) || !Objects.equals(item.getUnitAmount(), s.getAmountSubtotal())) return false;
        if (price != null) {
            var recurring = item.getRecurring();
            return "subscription".equals(s.getMode()) && price.equals(item.getId())
                    && Long.valueOf("yearly".equals(product) ? 24900 : 2999).equals(item.getUnitAmount())
                    && recurring != null && Long.valueOf(1).equals(recurring.getIntervalCount())
                    && ("yearly".equals(product) ? "year" : "month").equals(recurring.getInterval());
        }
        for (AiCreditPack pack : AiCreditPack.values()) {
            if (pack.name().equals(product)) {
                return "payment".equals(s.getMode()) && "AI_CREDIT_PACK".equals(s.getMetadata().get("type"))
                        && product.equals(s.getMetadata().get("packId"))
                        && Integer.toString(pack.credits()).equals(s.getMetadata().get("credits"))
                        && item.getRecurring() == null && Long.valueOf(pack.amountCents()).equals(item.getUnitAmount())
                        && Objects.equals(s.getAmountTotal(), item.getUnitAmount());
            }
        }
        return false;
    }
}
