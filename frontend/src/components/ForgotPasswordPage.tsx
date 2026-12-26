import SupportLinks from "./SupportLinks";
import { requestProblem } from "./recovery";
import { useState } from "react";
import type React from "react";
import { useNavigate } from "react-router-dom";
import { forgotPassword } from "../api/authApi";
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

export default function ForgotPasswordPage() {
  const navigate = useNavigate();
  const [email, setEmail] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [message, setMessage] = useState("");
  const [error, setError] = useState("");

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (submitting) return;
    setSubmitting(true);
    setMessage("");
    setError("");

    try {
      await forgotPassword(email.trim());
      setMessage("Request accepted. If the address is eligible, check your inbox and spam folder. Open the latest reset link to choose a new password.");
    } catch (err) {
      setError(requestProblem(err, "email"));
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <main className="auth-page" style={authPageStyle}>
      <Seo
        title="Reset Your TradePilot Coach Password"
        description="Request a password reset for your TradePilot Coach account."
        path="/forgot-password"
        robots="noindex,nofollow"
      />
      <AuthIntro />
      <section style={authFormShellStyle}>
        <div style={authPanelStyle}>
          <h2 style={{ margin: "0 0 8px", fontSize: 30 }}>Reset password</h2>
          <p style={{ margin: "0 0 24px", color: "#94a3b8", lineHeight: 1.55 }}>
            Enter your account email to request a password reset link.
          </p>

          <form aria-describedby={error ? "auth-error" : undefined} onSubmit={handleSubmit} style={{ display: "grid", gap: 18 }}>
            <label>
              <span style={authLabelStyle}>Email</span>
              <input
                required
                type="email"
                value={email}
                readOnly={submitting}
                onChange={(event) => { setEmail(event.target.value); setMessage(""); setError(""); }}
                autoComplete="email"
                style={authInputStyle}
                placeholder="you@example.com"
              />
            </label>

            {message && <div role="status" style={authMessageStyle}>{message}</div>}
            {error && <div role="alert" id="auth-error" style={authErrorStyle}>{error}</div>}

            <button
              type="submit"
              disabled={submitting}
              style={{ ...authButtonStyle, opacity: submitting ? 0.7 : 1 }}
            >
              {submitting ? "Requesting link…" : "Send reset link"}
            </button>
          </form>

          <p style={{ margin: "22px 0 0", color: "#94a3b8", textAlign: "center" }}>
            <button type="button" onClick={() => navigate("/login")} style={authLinkButtonStyle}>
              Back to login
            </button>
          </p>
          <SupportLinks />
        </div>
      </section>
    </main>
  );
}
