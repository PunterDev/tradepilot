import axios from "axios";

export function needsVerification(error: unknown) {
  if (!axios.isAxiosError(error)) return false;
  const data = error.response?.data;
  return error.response?.status === 403 && (data?.errorCode === "EMAIL_NOT_VERIFIED" ||
    [data?.message, data?.error, data?.userMessage].includes("Please verify your email before logging in."));
}

export function requestProblem(error: unknown, action: "login" | "register" | "verify" | "reset" | "email") {
  const response = axios.isAxiosError(error) ? error.response : undefined;
  if (response?.status === 429) {
    const wait = Number(response.headers?.["retry-after"]);
    return Number.isSafeInteger(wait) && wait > 0
      ? `Too many requests. Try again in ${wait} ${wait === 1 ? "second" : "seconds"}.`
      : "Too many requests. Please wait before trying again.";
  }
  if (response?.status === 400) {
    if (action === "verify" || action === "reset") {
      return "This link may be invalid, expired or already used. Open the latest email or request a new link.";
    }
    if (action === "register") return "Check your name, email and password. If you already registered, log in or reset your password.";
    if (action === "email") return "Check the email address and try again.";
  }
  if (action === "login" && response?.status === 401) return "Invalid email or password. Try again or reset your password.";
  if (action === "verify") return "Verification status unavailable. Try checking this link again.";
  return "We couldn’t confirm your request. Check your connection and try again.";
}
