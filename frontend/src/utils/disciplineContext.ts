// Older records can describe built-in checks as customer preferences.
const checks: Record<string, string> = {
  NO_TRADE_BEFORE_945: "Entry before 09:45 on the recorded clock",
  MAX_TRADES_PER_DAY: "More than five trades in a day",
  MAX_DAILY_LOSS_BREACH: "Daily loss reached $1,000",
};

export function disciplineContext(flag: { source?: string; ruleCode?: string; ruleTitle?: string; reason?: string | null }) {
  const check = flag.source === "SYSTEM" && flag.ruleCode && checks[flag.ruleCode];
  return check
    ? { title: check, reason: "System benchmark only. This check does not use your accepted limits." }
    : { title: flag.ruleTitle ?? flag.ruleCode ?? "Review flag", reason: flag.reason };
}
