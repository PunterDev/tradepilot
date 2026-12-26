import { useEffect, useRef, useState } from "react";
import axios from "axios";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import { verifyEmail } from "../api/authApi";
import Seo from "./Seo";
import SupportLinks from "./SupportLinks";
import VerificationRequest from "./VerificationRequest";
import { requestProblem } from "./recovery";
import {
  AuthIntro, authButtonStyle, authErrorStyle, authFormShellStyle,
  authLinkButtonStyle, authPageStyle, authPanelStyle,
} from "./authStyles";

export default function VerifyEmailPage() {
  const [params] = useSearchParams();
  const token = params.get("token");
  return <Verification key={token} token={token} />;
}

function Verification({ token }: { token: string | null }) {
  const navigate = useNavigate();
  const [error, setError] = useState("");
  const [retryable, setRetryable] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const request = useRef<ReturnType<typeof verifyEmail> | null>(null);

  useEffect(() => {
    if (!token) return;
    let current = true;
    // Reuse the single-use request when Strict Mode replays this effect.
    request.current ??= verifyEmail(token);
    request.current.then(() => {
      if (current) navigate("/login", { replace: true, state: { emailVerified: true } });
    }, cause => {
      if (!current) return;
      setRetryable(!axios.isAxiosError(cause) || cause.response?.status !== 400);
      setError(requestProblem(cause, "verify"));
    });
    return () => { current = false; };
  }, [attempt, navigate, token]);

  const checking = Boolean(token && !error);
  return (
    <main className="auth-page" style={authPageStyle}>
      <Seo title="Verify Your TradePilot Coach Email" description="Verify the email address for your TradePilot Coach account."
        path="/verify-email" robots="noindex,nofollow" />
      <AuthIntro />
      <section style={authFormShellStyle}>
        <div style={authPanelStyle}>
          <h2 style={{ marginTop: 0 }}>Verify email</h2>
          {checking ? <p role="status">Checking verification link…</p> : <>
            <p role="alert" style={authErrorStyle}>
              {error || "This link is incomplete. Open the full link from your email or request a new one."}
            </p>
            {retryable && (
              <button style={authButtonStyle} onClick={() => {
                request.current = null;
                setError("");
                setAttempt(value => value + 1);
              }}>Check link again</button>
            )}
            <VerificationRequest />
            <p>Already verified? You can log in.</p>
          </>}
          <Link style={authLinkButtonStyle} to="/login">Back to login</Link>
          <SupportLinks />
        </div>
      </section>
    </main>
  );
}
