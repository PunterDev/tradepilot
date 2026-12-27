import SupportLinks from "./SupportLinks";
import { useEffect, useMemo, useState } from "react";
import type React from "react";
import { needsVerification, requestProblem } from "./recovery";
import VerificationRequest from "./VerificationRequest";
import { useLocation, useNavigate } from "react-router-dom";
import {
  login,
  register,
  type AuthSession,
  type LoginRequest,
  type RegisterRequest,
} from "../api/authApi";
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
import { activationSourceFromSearch, persistActivationSource } from "../utils/activationRedirect";
import Seo from "./Seo";
import { readSeoAttributionPayload } from "../utils/seoAttribution";

type AuthMode = "login" | "register";

type AuthPageProps = {
  onAuthenticated: (session: AuthSession) => void;
  initialMode?: AuthMode;
  sessionMessage?: string;
};

export default function AuthPage({ onAuthenticated, initialMode = "login", sessionMessage = "" }: AuthPageProps) {
  const navigate = useNavigate();
  const location = useLocation();
  const sessionExpiredMessage =
    (location.state as { sessionExpiredMessage?: string } | null)?.sessionExpiredMessage ?? "";
  const verified = location.state?.emailVerified === true;
  const initialMessage = verified ? "Email verified. You can now log in." : sessionMessage || sessionExpiredMessage;
  const [mode, setMode] = useState<AuthMode>(initialMode);
  const [name, setName] = useState("");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [registered, setRegistered] = useState(false);
  const [invalidField, setInvalidField] = useState("");
  const [error, setError] = useState("");
  const [message, setMessage] = useState(initialMessage);
  const [unverifiedEmail, setUnverifiedEmail] = useState("");

  useEffect(() => {
    setMessage(initialMessage);
  }, [initialMessage]);

  const isRegister = mode === "register";
  const seoPath = location.pathname === "/register" || isRegister ? "/register" : "/login";
  const seoTitle = isRegister
    ? "Create a TradePilot Coach Account | AI Trading Journal for Futures Traders"
    : "Login to TradePilot Coach | AI Trading Journal and Futures Analytics";
  const seoDescription = isRegister
    ? "Create your TradePilot Coach account to import trades, track performance, and use AI coaching for futures trading improvement."
    : "Log in to TradePilot Coach to access your AI trading journal, futures analytics dashboard, coaching insights, and performance reports.";
  const copy = useMemo(
    () =>
      isRegister
        ? {
            title: "Create your account",
            subtitle: "Start with a private workspace for imports, journaling, and execution coaching.",
            action: "Create account",
            switchPrompt: "Already have an account?",
            switchAction: "Log in",
          }
        : {
            title: "Welcome back",
            subtitle: "Log in to continue your TradePilot Coach workspace.",
            action: "Log in",
            switchPrompt: "New to TradePilot Coach?",
            switchAction: "Create an account",
          },
    [isRegister]
  );

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setInvalidField("");
    if (submitting) return;
    setUnverifiedEmail("");
    setError("");
    setMessage("");
    if (isRegister && (!name.trim() || name.trim().length > 100)) {
      setInvalidField("name");
      event.currentTarget.querySelector<HTMLInputElement>('[data-field="name"]')?.focus();
      setError("Enter a name with 1 to 100 characters.");
      return;
    }
    if (isRegister && (!password.trim() || password.length > 100)) {
      setInvalidField("password");
      event.currentTarget.querySelector<HTMLInputElement>('[data-field="password"]')?.focus();
      setError("Use 8 to 100 characters for your password, including a non-space character.");
      return;
    }
    setSubmitting(true);

    try {
      const trimmedEmail = email.trim();
      const payload: LoginRequest | RegisterRequest = isRegister
        ? { name: name.trim(), email: trimmedEmail, password, seoAttribution: readSeoAttributionPayload() }
        : { email: trimmedEmail, password };

      if (isRegister) {
        await register(payload as RegisterRequest);
        persistActivationSource(activationSourceFromSearch(location.search));
        setRegistered(true);
        setUnverifiedEmail(trimmedEmail);
        setMode("login");
        setPassword("");
        return;
      }

      const session = await login(payload);
      onAuthenticated(session);
    } catch (err) {
      if (!isRegister && needsVerification(err)) {
        setUnverifiedEmail(email.trim());
        setPassword("");
      } else {
        setError(requestProblem(err, isRegister ? "register" : "login"));
      }
    } finally {
      setSubmitting(false);
    }
  }

  function switchMode(nextMode: AuthMode) {
    setInvalidField("");
    setMode(nextMode);
    setRegistered(false);
    setError("");
    setMessage("");
    setUnverifiedEmail("");
  }

  return (
    <main className="auth-page" style={authPageStyle}>
      <Seo title={seoTitle} description={seoDescription} path={seoPath} robots="noindex,nofollow" />
      <AuthIntro />

      <section style={authFormShellStyle}>
        <div style={authPanelStyle}>
          {unverifiedEmail ? <>
            <h2 style={{ marginTop: 0 }}>{registered ? "Check your email" : "Verify your email"}</h2>
            <p role="status" data-testid="auth-message">
              {registered && "Account created. "}Before logging in, open the verification link for <strong>{unverifiedEmail}</strong>.
            </p>
            <p>Check your spam folder too. If the email hasn’t arrived, request another link.</p>
            <VerificationRequest address={unverifiedEmail} />
            <button type="button" disabled={submitting} style={authLinkButtonStyle} aria-pressed={mode === "login"}
              onClick={() => switchMode("login")}>Back to login</button>
          </> : (<>
          <div style={{ display: "flex", gap: 8, marginBottom: 24 }}>
            <button
              type="button" disabled={submitting}
              onClick={() => switchMode("login")}
              style={{
                flex: 1,
                padding: "10px 12px",
                borderRadius: 8,
                border: "1px solid rgba(148,163,184,0.22)",
                background: mode === "login" ? "rgba(34,197,94,0.18)" : "transparent",
                color: mode === "login" ? "#bbf7d0" : "#94a3b8",
                fontWeight: 900,
                cursor: "pointer",
              }}
            >
              Login
            </button>
            <button
              type="button" disabled={submitting}
              aria-pressed={mode === "register"}
              onClick={() => switchMode("register")}
              style={{
                flex: 1,
                padding: "10px 12px",
                borderRadius: 8,
                border: "1px solid rgba(148,163,184,0.22)",
                background: mode === "register" ? "rgba(34,197,94,0.18)" : "transparent",
                color: mode === "register" ? "#bbf7d0" : "#94a3b8",
                fontWeight: 900,
                cursor: "pointer",
              }}
            >
              Register
            </button>
          </div>

          <h2 style={{ margin: "0 0 8px", fontSize: 30, lineHeight: 1.1 }}>{copy.title}</h2>
          <p style={{ margin: "0 0 24px", color: "#94a3b8", lineHeight: 1.55 }}>
            {copy.subtitle}
          </p>

          <form aria-describedby={error ? "auth-error" : undefined} onSubmit={handleSubmit} style={{ display: "grid", gap: 18 }}>
            {isRegister && (
              <label>
                <span style={authLabelStyle}>Name</span>
                <input
                  readOnly={submitting}
                  required
                  data-field="name"
                  aria-invalid={invalidField === "name" || undefined}
                  aria-describedby={invalidField === "name" ? "auth-error" : undefined}
                  value={name}
                  onChange={(event) => { if (invalidField === "name") { setInvalidField(""); setError(""); } setName(event.target.value); }}
                  autoComplete="name"
                  style={authInputStyle}
                  placeholder="Atish Shrestha"
                />
              </label>
            )}

            <label>
              <span style={authLabelStyle}>Email</span>
              <input
                readOnly={submitting}
                required
                type="email"
                data-testid="login-email"
                value={email}
                onChange={(event) => setEmail(event.target.value)}
                autoComplete="email"
                style={authInputStyle}
                placeholder="you@example.com"
              />
            </label>

            <label>
              <span style={authLabelStyle}>Password</span>
              <input
                readOnly={submitting}
                required
                type="password"
                data-testid="login-password"
                minLength={isRegister ? 8 : undefined}
                data-field="password"
                aria-invalid={invalidField === "password" || undefined}
                aria-describedby={invalidField === "password" ? "auth-error" : isRegister ? "password-help" : undefined}
                value={password}
                onChange={(event) => { if (invalidField === "password") { setInvalidField(""); setError(""); } setPassword(event.target.value); }}
                autoComplete={isRegister ? "new-password" : "current-password"}
                style={authInputStyle}
                placeholder={isRegister ? "At least 8 characters" : "Your password"}
              />
            </label>

            {isRegister && <small id="password-help">Use 8 to 100 characters for your password.</small>}
            {!isRegister && (
              <button
                type="button" disabled={submitting}
                onClick={() => navigate("/forgot-password")}
                style={{ ...authLinkButtonStyle, justifySelf: "end" }}
              >
                Forgot password?
              </button>
            )}

            {message && (
              <div role="status" data-testid="auth-message" style={authMessageStyle}>
                {message}
              </div>
            )}

            {error && (
              <div
                role="alert"
                id="auth-error" data-testid="login-error"
                style={authErrorStyle}
              >
                {error}
              </div>
            )}

            <button type="submit" data-testid="login-submit" disabled={submitting} style={{ ...authButtonStyle, opacity: submitting ? 0.7 : 1 }}>
              {submitting ? "Please wait..." : copy.action}
            </button>
          </form>

          <p style={{ margin: "22px 0 0", color: "#94a3b8", textAlign: "center" }}>
            {copy.switchPrompt}{" "}
            <button
              type="button" disabled={submitting}
              onClick={() => switchMode(isRegister ? "login" : "register")}
              style={authLinkButtonStyle}
            >
              {copy.switchAction}
            </button>
          </p>
          </>)}
          <SupportLinks />
        </div>
      </section>
    </main>
  );
}
