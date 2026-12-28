import type { CommitmentEvaluation, ProtectionCommitment } from "../api/accountSurvivalApi";
import { financial } from "./financial";

// Saved wall times have no offset. Preserve nonzero seconds and never infer a browser zone.
function clock(value?: string | null) {
  return value?.replace(/^(\d\d:\d\d):00(?:\.0+)?$/, "$1");
}

export function additionalTerms(c: ProtectionCommitment) {
  const terms: string[] = [];
  const start = clock(c.allowedWindowStart);
  const end = clock(c.allowedWindowEnd);
  if (start && end) terms.push(`Trading window ${start}–${end}`);
  else if (start || end) terms.push(`Incomplete window (${start ? "start " + start : "end " + end})`);
  if (c.requireFreshSetupConfirmation) terms.push("Fresh setup confirmation required");
  return terms;
}

export function savedTerms(c: ProtectionCommitment) {
  const terms: string[] = [];
  if (c.maxSessionLoss != null) terms.push(`Max session loss ${financial(c.maxSessionLoss)}`);
  if (c.maxAttempts != null) terms.push(`Max attempts ${c.maxAttempts}`);
  if (c.postLossPauseMinutes != null) terms.push(`Pause after loss ${c.postLossPauseMinutes} min`);
  if (c.maxNormalizedExposure != null) terms.push(`Max normalized exposure ${c.maxNormalizedExposure}`);
  return [...terms, ...additionalTerms(c)].join(" · ") || "Saved terms unavailable";
}

const outcomes: Record<string, string> = {
  COMPLETED: "Completed", BROKEN: "Broken", PARTIALLY_OBSERVED: "Partially observed", NOT_EVALUABLE: "Not evaluable",
};

export function acceptance(c: ProtectionCommitment) {
  const match = c.acceptedAt?.match(/^(\d{4}-\d\d-\d\d)T(\d\d:\d\d(?::\d\d(?:\.\d+)?)?)$/);
  return match ? `Accepted ${match[1]} ${clock(match[2])} (server time)` : "Accepted · time unavailable";
}

export function applicability(c: ProtectionCommitment, evaluation?: CommitmentEvaluation | null) {
  // effectiveSessionDate is the source review, never evidence of an eligible session.
  const date = evaluation?.evaluatedSessionDate;
  if (evaluation?.available && date && date > c.effectiveSessionDate &&
      evaluation.overallStatus === c.status && outcomes[c.status]) {
    return `Evaluated session ${date} · ${outcomes[c.status]}`;
  }
  if (c.status === "ACCEPTED") return "Eligible session unconfirmed";
  return outcomes[c.status] ? `Recorded outcome · ${outcomes[c.status]}. Session unconfirmed` : "Status unconfirmed";
}
