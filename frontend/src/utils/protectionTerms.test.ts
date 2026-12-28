import { describe, expect, it } from "vitest";
import type { ProtectionCommitment } from "../api/accountSurvivalApi";
import { acceptance, applicability, savedTerms } from "./protectionTerms";

const record: ProtectionCommitment = {
  id: 48, accountId: 7, effectiveSessionDate: "2026-10-12", acceptedAt: "2026-10-12T17:30:00",
  status: "ACCEPTED", source: "USER_MODIFIED",
};

describe("Saved protection", () => {
  it("separates acceptance from the review date", () => {
    expect(acceptance(record)).toBe("Accepted 2026-10-12 17:30 (server time)");
    expect(applicability(record)).toBe("Eligible session unconfirmed");
  });
  it("preserves server midnight and seconds", () => {
    expect(acceptance({ ...record, acceptedAt: "2026-10-13T00:00:05" })).toContain("2026-10-13 00:00:05");
  });
  it("leaves incomplete time unavailable", () => {
    expect(acceptance({ ...record, acceptedAt: "2026-10-13" })).toContain("unavailable");
  });
  it("shows all configured terms", () => {
    expect(savedTerms({ ...record, maxSessionLoss: "405.03", maxAttempts: 3, postLossPauseMinutes: 12,
      allowedWindowStart: "21:03:00", allowedWindowEnd: "01:09:30", maxNormalizedExposure: "2.5",
      requireFreshSetupConfirmation: true })).toBe(
      "Max session loss $405.03 · Max attempts 3 · Pause after loss 12 min · Max normalized exposure 2.5 · Trading window 21:03–01:09:30 · Fresh setup confirmation required");
  });
  it("does not invent missing or disabled terms", () => {
    expect(savedTerms({ ...record, requireFreshSetupConfirmation: false })).toBe("Saved terms unavailable");
    expect(savedTerms({ ...record, allowedWindowStart: "10:30" })).toBe("Incomplete window (start 10:30)");
  });
  it("preserves a saved zero minute value", () => {
    expect(savedTerms({ ...record, postLossPauseMinutes: 0 })).toBe("Pause after loss 0 min");
  });
  it("rejects source dates and inconsistent evaluations", () => {
    const broken = { ...record, status: "BROKEN" };
    const result = { available: true, rules: [], overallStatus: "BROKEN", evaluatedSessionDate: record.effectiveSessionDate };
    expect(applicability(broken, result)).toContain("Session unconfirmed");
    expect(applicability(record, { ...result, evaluatedSessionDate: "2026-10-14" })).toBe("Eligible session unconfirmed");
  });
  for (const status of ["COMPLETED", "BROKEN", "PARTIALLY_OBSERVED", "NOT_EVALUABLE"]) {
    it(`uses a confirmed evaluation for ${status}`, () => {
      const result = { available: true, rules: [], overallStatus: status, evaluatedSessionDate: "2026-10-15" };
      const actual = applicability({ ...record, status }, result);
      expect(actual).toContain("Evaluated session 2026-10-15");
      expect(actual.toUpperCase()).toContain(status.replace(/_/g, " "));
    });
  }
});
