import Decimal from "decimal.js-light";

/** Preserve measured zero. Do not coerce missing values, flags or blank strings. */
export function measurement(value: unknown): number | null {
  if (typeof value === "number") return Number.isFinite(value) ? value || 0 : null;
  if (typeof value !== "string") return null;
  const decimal = value.trim();
  if (!/^[+-]?(?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?$/i.test(decimal)) return null;
  const n = Number(decimal);
  return Number.isFinite(n) ? n || 0 : null;
}

export function financial(value: unknown, unit: "usd" | "percent" | "ratio" = "usd") {
  const n = measurement(value);
  if (n === null) return "N/A";
  const prefix = unit === "usd" ? "$" : "";
  const suffix = unit === "percent" ? "%" : "";
  if (n !== 0 && Math.abs(n) < 0.01) return (n < 0 ? "−" : "") + "<" + prefix + "0.01" + suffix;
  if (unit === "ratio" && typeof value === "string" && /^\d+\.\d{2}$/.test(value)) return value;
  return prefix + n.toFixed(2) + suffix;
}

// Covers numeric(18,2) inputs, PostgreSQL division scale and accumulated trade counts.
// Use an isolated constructor so chart-library settings cannot change financial arithmetic.
const FinancialDecimal = Decimal.clone({ precision: 80 });

export function decimalValue(value: unknown): string | number | null {
  const n = measurement(value);
  if (n === null || n === 0) return n;
  return typeof value === "string" ? value.trim().replace(/^\+/, "") : n;
}

export function sumMeasurements(values: readonly unknown[]) {
  let total: Decimal | undefined;
  for (const value of values) {
    const amount = decimalValue(value);
    if (amount !== null) total = total ? total.plus(amount) : new FinancialDecimal(amount);
  }
  if (!total) return null;
  // Keep the numeric representation only when its decimal spelling round-trips.
  const n = total.toNumber();
  return Number.isFinite(n) && total.eq(n) ? n : total.toString();
}

// Converting an otherwise safe cent amount with binary multiplication can shift it by a cent.
export function amountCents(amount: string | number) {
  return new FinancialDecimal(amount).times(100).toDecimalPlaces(0, Decimal.ROUND_HALF_UP).toNumber();
}

export function riskMultiple(value: unknown, signed = false) {
  const r = decimalValue(value);
  if (r === null) return "N/A";
  const amount = new FinancialDecimal(r);
  if (amount.isZero()) return "0.00R";
  const rounded = amount.abs().toFixed(2, Decimal.ROUND_HALF_UP);
  const sign = amount.isNegative() ? "-" : signed ? "+" : "";
  if (rounded === "0.00") return (amount.isNegative() ? "−" : sign) + "<0.01R";
  return sign + rounded + "R";
}

export function financialTone(value: unknown) {
  const n = measurement(value);
  if (n !== null && n !== 0) return n > 0 ? "positive" : "negative";
}

export function financialColor(value: unknown) {
  const tone = financialTone(value);
  return tone === "positive" ? "#34d399" : tone === "negative" ? "#fb7185" : "#cbd5e1";
}
