package com.tradepilot.billing;

public record CheckoutStatus(String state, String product, String checkoutUrl) {}
