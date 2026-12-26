import { describe, expect, it } from "vitest";
import { needsVerification, requestProblem } from "./recovery";

const failure = (status: number, data: object = {}, headers: object = {}) =>
  ({ isAxiosError: true, response: { status, data, headers } });

describe("Customer recovery", () => {
  it("uses the verification code across wording changes", () => {
    expect(needsVerification(failure(403, { errorCode: "EMAIL_NOT_VERIFIED" }))).toBe(true);
  });
  it("keeps unrelated denials separate", () => {
    expect(needsVerification(failure(403, { errorCode: "ACCESS_DENIED" }))).toBe(false);
  });
  it("uses the service wait interval", () => {
    expect(requestProblem(failure(429, {}, { "retry-after": "37" }), "email")).toContain("37 seconds");
  });
  it("never treats a temporary outage as an expired link", () => {
    expect(requestProblem(failure(503), "verify")).toContain("unavailable");
    expect(requestProblem(new Error(), "reset")).not.toContain("expired");
  });
  it("avoids revealing existing registrations", () => {
    expect(requestProblem(failure(400, { error: "Email is already registered" }), "register"))
      .toEqual(requestProblem(failure(400), "register"));
  });
  it("offers a new link for a rejected reset", () => {
    expect(requestProblem(failure(400), "reset")).toContain("request a new link");
  });
});
