import SupportLinks from "./SupportLinks";
import { requestProblem } from "./recovery";
import { useState } from "react";
import type React from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import { resetPassword } from "../api/authApi";
import Seo from "./Seo";
import {
  AuthIntro,
  authButtonStyle,
  authErrorStyle,
  authFormShellStyle,
  authInputStyle,
  authLabelStyle,
  authLinkButtonStyle,
  authMessageStyle,
  authPageStyle,
  authPanelStyle,
} from "./authStyles";

export default function ResetPasswordPage() {
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const [password, setPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const token = searchParams.get("token");
  const [submitting, setSubmitting] = useState(false);
  const [message, setMessage] = useState("");
  const [invalidField, setInvalidField] = useState("");
  const [error, setError] = useState("");

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setInvalidField("");
    if (submitting || message) return;
    if (!password.trim() || password.length > 100) {
      setInvalidField("password");
      event.currentTarget.querySelector<HTMLInputElement>('[data-field="password"]')?.focus();
      setError("Use 8 to 100 characters, including a non-space character.");
      return;
    }
    setSubmitting(true);
    setMessage("");
    setError("");

    if (password !== confirmPassword) {
      setInvalidField("confirmPassword");
      event.currentTarget.querySelector<HTMLInputElement>('[data-field="confirmPassword"]')?.focus();
      setError("Passwords do not match.");
      setSubmitting(false);
      return;
    }

    try {
      if (!token) return;
      await resetPassword(token, password);
      setMessage("Password reset. Log in with your new password.");
      setPassword("");
      setConfirmPassword("");
    } catch (err) {
      setError(requestProblem(err, "reset"));
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <main className="auth-page" style={authPageStyle}>
      <Seo
        title="Choose a New TradePilot Coach Password"
        description="Set a new password for your TradePilot Coach account."
        path="/reset-password"
        robots="noindex,nofollow"
      />
      <AuthIntro />
      <section style={authFormShellStyle}>
        <div style={authPanelStyle}>
          <h2 style={{ margin: "0 0 8px", fontSize: 30 }}>Choose a new password</h2>
          {!token ? <p role="alert">This reset link is incomplete. Request a new link below.</p> : message ? <p role="status" style={authMessageStyle}>{message}</p> : <>
          <p id="password-help" style={{ margin: "0 0 24px", color: "#94a3b8", lineHeight: 1.55 }}>
            Use 8 to 100 characters.
          </p>

          <form aria-describedby={error ? "auth-error" : undefined} onSubmit={handleSubmit} style={{ display: "grid", gap: 18 }}>
            <label>
              <span style={authLabelStyle}>New password</span>
              <input
                readOnly={submitting}
                required
                minLength={8}
                type="password"
                data-field="password"
                aria-invalid={invalidField === "password" || undefined}
                aria-describedby={invalidField === "password" ? "auth-error" : "password-help"}
                value={password}
                onChange={(event) => { if (invalidField === "password") { setInvalidField(""); setError(""); } setPassword(event.target.value); }}
                autoComplete="new-password"
                style={authInputStyle}
                placeholder="At least 8 characters"
              />
            </label>

            <label>
              <span style={authLabelStyle}>Confirm password</span>
              <input
                readOnly={submitting}
                required
                minLength={8}
                type="password"
                data-field="confirmPassword"
                aria-invalid={invalidField === "confirmPassword" || undefined}
                aria-describedby={invalidField === "confirmPassword" ? "auth-error" : undefined}
                value={confirmPassword}
                onChange={(event) => { if (invalidField === "confirmPassword") { setInvalidField(""); setError(""); } setConfirmPassword(event.target.value); }}
                autoComplete="new-password"
                style={authInputStyle}
                placeholder="Repeat new password"
              />
            </label>

            {error && <div role="alert" id="auth-error" style={authErrorStyle}>{error}</div>}

            <button
              type="submit"
              disabled={submitting}
              style={{ ...authButtonStyle, opacity: submitting ? 0.7 : 1 }}
            >
              {submitting ? "Resetting..." : "Reset password"}
            </button>
          </form>

          </>}
          {!message && <p><Link to="/forgot-password" style={authLinkButtonStyle}>Request a new reset link</Link></p>}
          <button type="button" onClick={() => navigate("/login")} style={message ? authButtonStyle : authLinkButtonStyle}>Back to login</button>
          <SupportLinks />
        </div>
      </section>
    </main>
  );
}
