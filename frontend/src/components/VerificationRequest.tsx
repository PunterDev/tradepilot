import { useState } from "react";
import { resendVerification } from "../api/authApi";
import { requestProblem } from "./recovery";
import { authButtonStyle, authErrorStyle, authInputStyle, authLabelStyle, authMessageStyle } from "./authStyles";

export default function VerificationRequest({ address }: { address?: string }) {
  const [email, setEmail] = useState("");
  const [pending, setPending] = useState(false);
  const [accepted, setAccepted] = useState(false);
  const [problem, setProblem] = useState("");

  return (
    <form aria-describedby={problem ? "resend-error" : undefined} style={{ display: "grid", gap: 12, marginBlock: 16 }} onSubmit={async event => {
      event.preventDefault();
      if (pending) return;
      setPending(true);
      setProblem("");
      setAccepted(false);
      try {
        await resendVerification(address ?? email.trim());
        setAccepted(true);
      } catch (error) {
        setProblem(requestProblem(error, "email"));
      } finally {
        setPending(false);
      }
    }}>
      {!address && <label>
        <span style={authLabelStyle}>Registration email</span>
        <input autoComplete="email" required type="email" readOnly={pending}
          style={authInputStyle} value={email} onChange={event => {
            setEmail(event.target.value);
            setAccepted(false);
            setProblem("");
          }} />
      </label>}
      {problem && <div id="resend-error" role="alert" style={authErrorStyle}>{problem}</div>}
      {accepted && <div role="status" style={authMessageStyle}>
        Request accepted. If verification is still needed, check your inbox and spam folder for the latest link.
      </div>}
      <button style={authButtonStyle} disabled={pending}>
        {pending ? "Requesting link…" : "Resend verification email"}
      </button>
    </form>
  );
}
