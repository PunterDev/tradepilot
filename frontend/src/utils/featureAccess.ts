import type { Subscription } from "../types/billing";

export type Feature =
  | "CSV_IMPORT"
  | "PNL_CALENDAR"
  | "BASIC_ANALYTICS"
  | "AI_TRADE_REVIEW"
  | "SESSION_REVIEW"
  | "DAILY_COACH"
  | "WEEKLY_COACH"
  | "TRADING_DNA"
  | "AI_LEAK_DETECTOR"
  | "PERFORMANCE_TIMELINE"
  | "PLAYBOOK"
  | "ADVANCED_ANALYTICS";

const freeFeatures = new Set<Feature>([
  "CSV_IMPORT",
  "PNL_CALENDAR",
  "BASIC_ANALYTICS",
  "AI_TRADE_REVIEW",
]);

export function hasFeature(feature: Feature, subscription: Subscription | null) {
  return subscription?.plan === "PRO" || freeFeatures.has(feature);
}

export function featureLabel(feature: Feature) {
  return feature
    .toLowerCase()
    .split("_")
    .map((part) => part.charAt(0).toUpperCase() + part.slice(1))
    .join(" ");
}
