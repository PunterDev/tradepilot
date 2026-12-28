import { acceptance, additionalTerms, applicability } from "../utils/protectionTerms";
import { useId, useEffect, useRef, useState } from "react";
import { acceptProtectionCommitment, evaluateProtectionCommitment, getAccountSurvivalAccess, getCommitmentEvaluation, getProtectionCommitment, getRiskProfile, getSurvivalAssessment, saveProtectionCommitment, saveRiskProfile, type AccountSurvivalAccess, type CommitmentEvaluation, type CrossAccountContinuationEvidence, type ProtectionCommitment, type RiskProfile, type SurvivalAssessment } from "../api/accountSurvivalApi";
import { button, card, input, label, mutedText, sectionTitle } from "../styles/dashboardStyles";

export default function AccountSurvivalReview({ accountId, date }: { accountId: number; date: string }) {
  return <AccountSurvivalReviewSelection key={`${accountId}\u0000${date}`} accountId={accountId} date={date} />;
}

function AccountSurvivalReviewSelection({ accountId, date }: { accountId: number; date: string }) {
  const [assessment, setAssessment] = useState<SurvivalAssessment | null>(null); const [commitment, setCommitment] = useState<ProtectionCommitment | null>(null); const [evaluation, setEvaluation] = useState<CommitmentEvaluation | null>(null);
  const [profile, setProfile] = useState<RiskProfile | null>();
  const [draft, setDraft] = useState<Partial<RiskProfile> | null>(null);
  const [profileStatus, setProfileStatus] = useState<"idle" | "pending" | "saved" | "uncertain" | "unavailable" | "refreshing">("idle");
  const [invalidProfile, setInvalidProfile] = useState<Partial<RiskProfile>>();
  const [rejection, setRejection] = useState("");
  const [access, setAccess] = useState<AccountSurvivalAccess | null>(null);
  const [editingProfile, setEditingProfile] = useState(false); const [editingCommitment, setEditingCommitment] = useState(false); const [saving, setSaving] = useState(false); const [loading, setLoading] = useState(true); const [error, setError] = useState<string | null>(null); const [showEvidence, setShowEvidence] = useState(false);
  const mounted = useRef(false); const generation = useRef(0); const selection = useRef<RequestContext | null>(null);
  const loadSequence = useRef(0); const mutationSequence = useRef(0); const pendingMutation = useRef<{ generation: number; id: number } | null>(null);
  const [lookupFailed, setLookupFailed] = useState(false);
  const [loadedGeneration, setLoadedGeneration] = useState(0);
  const currentContext = () => selection.current;
  const isCurrent = (context: RequestContext) => mounted.current && selection.current === context;
  const load = async (context: RequestContext) => {
    if (!isCurrent(context)) return;
    const requestSequence = ++loadSequence.current;
    setLoading(true);
    try {
      const [nextAccess, nextAssessment, nextProfile, nextCommitment] = await Promise.all([getAccountSurvivalAccess(context.accountId), getSurvivalAssessment(context.accountId, context.date), getRiskProfile(context.accountId).catch(() => undefined), getProtectionCommitment(context.accountId, context.date)]);
      if (nextAssessment.accountId !== context.accountId ||
          (nextAssessment.sessionDate && nextAssessment.sessionDate !== context.date) ||
          (nextProfile && nextProfile.accountId !== context.accountId) ||
          (nextCommitment && (nextCommitment.accountId !== context.accountId || nextCommitment.effectiveSessionDate !== context.date))) {
        throw new Error("Account or review date mismatch");
      }
      let nextEvaluation: CommitmentEvaluation | null = null; let evaluationLoadFailed = false;
      try { if (nextCommitment) nextEvaluation = await getCommitmentEvaluation(context.accountId, context.date); } catch { evaluationLoadFailed = true; }
      if (!isCurrent(context) || requestSequence !== loadSequence.current) return;
      if (nextProfile === undefined) {
        setProfileStatus(previous => previous === "uncertain" ? previous : "unavailable");
      } else {
        setProfile(nextProfile || null);
        setProfileStatus("idle");
      }
      setLookupFailed(evaluationLoadFailed);
      setAccess(nextAccess); setAssessment(nextAssessment); setCommitment(nextCommitment);
      setEvaluation(previous => {
        // Preserve only a confirmed grade for this exact commitment on a failed refresh.
        if (evaluationLoadFailed && previous?.available && nextCommitment?.id &&
            commitment?.id === nextCommitment.id && previous.overallStatus === nextCommitment.status) return previous;
        return nextEvaluation;
      });
      setError(evaluationLoadFailed ? "Unable to load the commitment evaluation." : null); setLoadedGeneration(context.generation);
    } catch {
      if (isCurrent(context) && requestSequence === loadSequence.current) { setAccess(null); setError("Unable to verify Account Survival access. Try again before using premium actions."); setLoadedGeneration(context.generation); }
    } finally { if (isCurrent(context) && requestSequence === loadSequence.current) setLoading(false); }
  };
  useEffect(() => {
    mounted.current = true;
    const context = { accountId, date, generation: ++generation.current }; selection.current = context; loadSequence.current += 1; pendingMutation.current = null;
    setAccess(null); setAssessment(null); setProfile(undefined); setCommitment(null); setEvaluation(null); setError(null); setEditingProfile(false); setEditingCommitment(false); setSaving(false); setLoading(true);
    void load(context);
    return () => { mounted.current = false; generation.current += 1; selection.current = null; loadSequence.current += 1; pendingMutation.current = null; };
  }, [accountId, date]);
  function beginMutation() {
    const context = currentContext();
    if (!context || !isCurrent(context)) return null;
    if (pendingMutation.current?.generation === context.generation) return null;
    const token = { generation: context.generation, id: ++mutationSequence.current }; pendingMutation.current = token; setSaving(true); setError(null);
    return { context, token };
  }
  function finishMutation(context: RequestContext, token: { generation: number; id: number }) {
    if (isCurrent(context) && pendingMutation.current?.generation === token.generation && pendingMutation.current.id === token.id) { pendingMutation.current = null; setSaving(false); }
  }
  async function handleMutationFailure(context: RequestContext, cause: unknown, fallback: string, reloadForOtherFailure = false) {
    if (!isCurrent(context)) return;
    const message = errorMessage(cause, fallback); setError(message);
    const denial = entitlementDenial(cause);
    if (denial) {
      setAccess(previous => restrictedAccess(previous, denial)); setEditingCommitment(false);
      try { const refreshed = await getAccountSurvivalAccess(context.accountId); if (isCurrent(context)) setAccess(refreshed); }
      catch { if (isCurrent(context)) setError(`${errorMessage(cause, fallback)} Access could not be refreshed; premium actions remain disabled.`); }
    } else if (reloadForOtherFailure) { await load(context); if (isCurrent(context)) setError(message); }
  }
  async function updateProfile(refresh = false) {
    const started = beginMutation();
    if (!started) return;
    const { context, token } = started;
    const submitted = draft ?? profile;
    setProfileStatus(refresh ? "refreshing" : "pending");
    setInvalidProfile(undefined);
    setRejection("");
    let reading = refresh;
    try {
      let confirmed: RiskProfile | null;
      if (refresh) {
        confirmed = await getRiskProfile(accountId);
      } else {
        confirmed = await saveRiskProfile(accountId, { ...submitted });
        if (!isCurrent(context)) return;
        if (!confirmed) {
          reading = true;
          confirmed = await getRiskProfile(accountId);
        }
      }
      if (!isCurrent(context)) return;
      if (confirmed === undefined || (!refresh && !confirmed) || (confirmed && confirmed.accountId !== accountId)) {
        throw new Error("Unconfirmed profile");
      }
      setProfile(confirmed || null);
      // An edit made during the PUT is a different immutable draft.
      setDraft(current => {
        if (!current || current !== submitted) return current;
        if (!refresh) return null;
        // A timed-out write may already have been saved. Keep any differing inputs.
        const fields = ["currentBalance", "failureThreshold", "dailyLossLimit", "plannedRiskPerTrade",
          "personalMaxContracts", "firmMaxContracts"] as const;
        return fields.every(key => {
          const value = current[key], saved = confirmed?.[key];
          return value == null || saved == null ? value == saved : Number(value) === Number(saved);
        }) ? null : current;
      });
      setProfileStatus(refresh ? "idle" : "saved");
      try {
        const next = await getSurvivalAssessment(accountId, date);
        if (!isCurrent(context)) return;
        if (next.accountId !== accountId || (next.sessionDate && next.sessionDate !== date)) throw new Error();
        setAssessment(next);
      } catch {
        if (isCurrent(context)) setError("The survival assessment could not be refreshed. Its figures may be outdated.");
      }
    } catch (cause) {
      if (!isCurrent(context)) return;
      const status = (cause as { response?: { status?: number } })?.response?.status;
      if (!reading && (status === 400 || status === 422 || entitlementDenial(cause))) {
        setProfileStatus("idle");
        if (status === 400 || status === 422) setInvalidProfile(submitted ?? undefined);
        setRejection("Changes were not saved. " + errorMessage(cause, "Check the risk profile values."));
        if (entitlementDenial(cause)) await handleMutationFailure(context, cause, "Access unavailable.");
      } else {
        setProfileStatus(refresh && profileStatus !== "uncertain" ? "unavailable" : "uncertain");
      }
    } finally {
      finishMutation(context, token);
    }
  }
  const needsCheck = profileStatus === "uncertain" || profileStatus === "unavailable";
  const profileMessage = profileStatus === "pending" ? "Saving changes…"
    : profileStatus === "refreshing" ? "Checking saved preferences…"
    : profileStatus === "uncertain" ? "We couldn’t confirm whether your changes were saved. Refresh your settings to check."
    : profileStatus === "unavailable" ? "Saved preferences unavailable. Refresh to check."
    : rejection || (draft ? "Unsaved changes." : profileStatus === "saved" ? "Risk preferences saved." : "");
  async function saveCommitment() { const started = beginMutation(); if (!started) return; const { context, token } = started; try { const next = await saveProtectionCommitment(context.accountId, { ...commitment, effectiveSessionDate: context.date }); if (!isCurrent(context)) return; setCommitment(next); setEditingCommitment(false); } catch (cause: unknown) { await handleMutationFailure(context, cause, "Check the commitment values and try again."); } finally { finishMutation(context, token); } }
  async function accept() { if (!commitment) return; const started = beginMutation(); if (!started) return; const { context, token } = started; try { const next = await acceptProtectionCommitment(context.accountId, context.date); if (isCurrent(context)) setCommitment(next); } catch (cause: unknown) { await handleMutationFailure(context, cause, "Unable to accept this commitment.", true); } finally { finishMutation(context, token); } }
  async function evaluate() { const started = beginMutation(); if (!started) return; const { context, token } = started; try { const next = await evaluateProtectionCommitment(context.accountId, context.date); if (!isCurrent(context)) return; setEvaluation(next); await load(context); } catch (cause: unknown) { await handleMutationFailure(context, cause, "Unable to evaluate this commitment.", true); } finally { finishMutation(context, token); } }
  if (loading || !selection.current || loadedGeneration !== selection.current.generation) return <section style={{ ...card, marginBottom: 20 }} role="status" aria-live="polite">Loading Account Survival review...</section>;
  if (!assessment || !access) return <section style={{ ...card, marginBottom: 20 }} role="alert">{error ?? "Unable to load the Account Survival review."}</section>;
  const incomplete = assessment.state === "INSUFFICIENT_DATA";
  return <section style={{ ...card, marginBottom: 20 }} aria-labelledby="survival-review-title">
    <header style={header}><div><p style={eyebrow}>Account Survival Review</p><h2 id="survival-review-title" style={sectionTitle}>{incomplete ? "Insufficient data" : humanize(assessment.state)}</h2><p style={mutedText}>{assessment.primaryThreat}</p></div><span style={statusStyle(assessment.state)}>{humanize(assessment.state)}</span></header>
    {error && <p role="alert" style={{ color: "#fda4af" }}>{error}</p>}
    <AccessNotice access={access} hasPreservedRecords={Boolean(commitment)} />
    {incomplete ? <><p style={mutedText}>The review does not infer a threshold or a typical loss. Add the values you know, then import more realized losses if needed.</p>{profile !== undefined && <button type="button" onClick={() => { setEditingProfile(true); document.querySelector<HTMLInputElement>("#risk-preferences input")?.focus(); }} style={button}>Complete risk profile</button>}</> : <div style={metricGrid}>
      <Metric label="Remaining buffer" hint="Current balance minus your configured failure threshold." value={money(assessment.remainingBuffer)} /><Metric label="Planned / typical loss" hint="Planned 1R stays separate from median realized loss." value={`${money(assessment.plannedRiskPerTrade)} / ${money(assessment.typicalLoss)}`} /><Metric label="Loss capacity" hint="Estimated normal losses remaining at the observed typical loss." value={`${number(assessment.normalLossCapacity).toFixed(1)} losses`} /><Metric label="Size limits" hint="Firm, personal, and calculated sustainable size are separate limits." value={`${assessment.firmMaxContracts ?? "—"} / ${assessment.personalMaxContracts ?? "—"} / ${assessment.sustainableMaxContracts ?? "—"}`} />
    </div>}
    <button type="button" style={secondaryButton} onClick={() => setShowEvidence(value => !value)} aria-expanded={showEvidence}>{showEvidence ? "Hide evidence" : "Show evidence and limitations"}</button>
    {showEvidence && <div style={evidence}><strong>Evidence: {humanize(assessment.evidenceStrength)}</strong><p style={mutedText}>Typical loss uses the median of the most recent realized losses. Calculation version: {assessment.calculationVersion}.</p>{assessment.missingDataReasons.map(reason => <p key={reason} style={mutedText}>{reason}</p>)}</div>}
    <section style={{ marginBlock: 16 }}>
      <strong>Current risk preferences</strong>
      {profileMessage && <p role={rejection || needsCheck ? "alert" : "status"}>{profileMessage}</p>}
      {needsCheck && <button type="button" style={secondaryButton} disabled={saving} onClick={() => void updateProfile(true)}>Refresh risk preferences</button>}
      {profile !== undefined && <p style={mutedText}>{needsCheck && "Last confirmed: "}{profile
        ? <>Daily loss limit {money(profile.dailyLossLimit)} · Personal maximum {profile.personalMaxContracts ?? "—"} contracts
          {profile.primaryWindowStart && profile.primaryWindowEnd && <> · Preferred hours {profile.primaryWindowStart}–{profile.primaryWindowEnd}</>}
          {profile.timezone && <> · {profile.timezone}</>}</>
        : "No saved risk profile available."}</p>}
      <p style={mutedText}>Profile settings and calculated size estimates are separate from commitments. TradePilot does not block orders.</p>
    </section>
    <TurningPoint assessment={assessment} />
    <section style={commitmentCard}><div style={header}><div><p style={eyebrow}>Next-Session Protection</p><h3 style={{ ...sectionTitle, fontSize: 18 }}>A measurable next-session commitment</h3></div>{commitment?.status === "ACCEPTED" && <span style={statusStyle("ACCEPTED")}>Accepted</span>}</div>
      {editingCommitment && access.premiumAccess ? <CommitmentForm commitment={commitment} date={date} onChange={setCommitment} onSave={() => void saveCommitment()} saving={saving} /> : <>{commitment ? <>
        <p style={mutedText}>{commitment.status === "DRAFT"
          ? "Draft · not accepted"
          : acceptance(commitment)} · Source review {commitment.effectiveSessionDate}</p>
        <CommitmentSummary commitment={commitment} />
        <details style={{ ...mutedText, marginBlock: 12 }}>
          <summary style={{ cursor: "pointer" }}>How these terms apply</summary>
          {commitment.status === "DRAFT" && <p>A blank session loss can be filled with twice your typical loss when you save. Check the draft before accepting.</p>}
          <p>Only explicit acceptance saves a commitment for a later eligible session. The source date identifies the review that prompted it. A later date alone cannot confirm eligibility.</p>
          <p>Attempts count completed round trips. Exposure uses normalized units (10 for one NQ or ES, 1 for one MNQ or MES). A pause starts after a realized loss.</p>
          <p>Entry windows use the profile zone at evaluation, with New York as fallback. The saved terms do not include a historical zone. Completed trades alone cannot confirm a fresh setup.</p>
        </details>
      </> : <p style={mutedText}>Consider a suggested limit or choose your own protection rule that can be reviewed after the next eligible imported session. {!access.rolloutAvailable ? "Commitment changes are unavailable in this release." : !access.premiumAccess && "Check your access in Billing before changing commitments."}</p>}{access.premiumAccess && <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>{(!commitment || commitment.status === "DRAFT") && <button type="button" style={button} onClick={() => setEditingCommitment(true)}>{commitment ? "Edit commitment" : "Create commitment"}</button>}{commitment?.status === "DRAFT" && <button type="button" style={secondaryButton} disabled={saving} onClick={() => void accept()}>Accept commitment</button>}{commitment && commitment.status !== "DRAFT" && <button type="button" style={secondaryButton} disabled={saving} onClick={() => void evaluate()}>{saving ? "Evaluating..." : "Evaluate commitment"}</button>}</div>}{commitment && <>
        {lookupFailed && <div>
          <p>Evaluation details unavailable</p>
          <button type="button" style={secondaryButton} disabled={saving} onClick={() => {
            const context = currentContext();
            if (context) void load(context);
          }}>Retry evaluation lookup</button>
        </div>}
        {commitment.status !== "DRAFT" && (
          evaluation?.available && evaluation.evaluatedSessionDate && evaluation.evaluatedSessionDate > date &&
          (commitment.status === "ACCEPTED" || evaluation.overallStatus === commitment.status)
            ? <EvaluationResults evaluation={evaluation} />
            : <>
              <p style={mutedText}>{applicability(commitment)}</p>
              {!lookupFailed && commitment.status === "ACCEPTED" && !evaluation?.available &&
                <EvaluationResults evaluation={evaluation} />}
            </>
        )}
      </>}</>}
    </section>
    {profile !== undefined && (editingProfile || incomplete || draft) && (
      <RiskProfileForm profile={draft ?? profile ?? {}} saving={saving} needsCheck={needsCheck} pending={profileStatus === "pending"}
        rejected={invalidProfile != null && invalidProfile === (draft ?? profile)} message={profileMessage} onChange={value => {
          setDraft(value);
          setRejection("");
          setProfileStatus(previous => previous === "saved" ? "idle" : previous);
        }} onSave={() => void updateProfile()} />
    )}
  </section>;
}
function AccessNotice({ access, hasPreservedRecords }: { access: AccountSurvivalAccess; hasPreservedRecords: boolean }) { if (access.premiumAccess) return null; const title = !access.rolloutAvailable ? "Rollout unavailable" : hasPreservedRecords ? "Read-only access" : "Free preview"; return <aside style={accessNotice} aria-label="Account Survival access"><strong>{title}</strong><p style={{ ...mutedText, marginBottom: 0 }}>{access.message} Protection commitments are risk controls, not a guarantee of account survival or profitability.</p></aside>; }
function TurningPoint({ assessment }: { assessment: SurvivalAssessment }) {
  const point = assessment.turningPoint;
  const parts = point.breakdown;
  return (
    <section style={turningCard}>
      <p style={eyebrow}>Session Turning Point</p>
      {!point.detected ? (
        <p style={mutedText}>{point.limitations.find(text => text.startsWith("Comparison unavailable"))
          ?? "No evidence-backed turning point was detected for this session."}</p>
      ) : (
        <>
          <h3 style={{ marginTop: 0, fontSize: 18 }}>{point.crossAccountEvidence
            ? "Cross-account continuation" : "Your session changed at " + formatTime(point.timestamp)}</h3>
          {point.crossAccountEvidence && <CrossAccountEvidence evidence={point.crossAccountEvidence} />}
          {point.observableFacts.map(fact => <p key={fact}>{fact}</p>)}
          <div style={metricGrid}>
            <Metric label="Before action" value={money(point.pnlBefore)} />
            {parts && <>
              <Metric label="Triggering trade" value={money(parts.trigger)} />
              <Metric label="After trigger" value={money(parts.afterTrigger)} />
              <Metric label="Later losses" value={money(parts.laterLosses)} />
              <Metric label="Later winners" value={money(parts.laterWins)} />
              <Metric label="Later net" value={money(parts.laterNet)} />
            </>}
            <Metric label="Final session" value={money(point.finalSessionPnl)} />
          </div>
          <h4>Hypothetical stop before this entry</h4>
          <p>If trading had stopped before this action, the session result would have been {money(point.stopBeforeActionPnl)}
            {" "}instead of {money(point.finalSessionPnl)}. This skips the entry and all later trades
            {point.crossAccountEvidence ? " across the participating accounts" : ""}. This is not realized savings.</p>
          <div style={metricGrid}>
            <Metric label="Stop-before-action" value={money(point.stopBeforeActionPnl)} />
            <Metric label="Difference vs actual" value={money(point.netImpact)} />
          </div>
          <p>Gross losses avoided: {money(point.lossesAvoided)}. Winners forgone: {money(point.winnersForgone)}.</p>
          {point.limitations.map(item => <p key={item} style={mutedText}>{item}</p>)}
        </>
      )}
    </section>
  );
}

function CrossAccountEvidence({ evidence }: { evidence: CrossAccountContinuationEvidence }) { const [expanded, setExpanded] = useState(false); return <section style={evidenceCard}><button type="button" style={evidenceSummary} onClick={() => setExpanded(value => !value)} aria-expanded={expanded}>Cross-account evidence</button>{expanded && <><div style={metricGrid}><Metric label="Source account" value={accountNames(evidence.sourceAccounts)} /><Metric label="Later account" value={accountNames(evidence.laterAccounts)} /><Metric label="Elapsed time" value={elapsed(evidence.elapsedSeconds)} /><Metric label="Instrument / direction" value={`${evidence.instrumentFamily} ${evidence.direction}`} /><Metric label="Previous exposure" value={`${number(evidence.previousNormalizedExposure).toFixed(2)} units`} /><Metric label="New exposure" value={`${number(evidence.newNormalizedExposure).toFixed(2)} units`} /><Metric label="Evidence strength" value={humanize(evidence.confidence)} /></div><p style={mutedText}>Data limitations: {evidence.limitations.join(" ")}</p><p style={mutedText}>Timestamp precision: {humanize(evidence.timestampPrecision)}. Previous realized loss: {money(evidence.previousRealizedLoss)}.</p></>}</section>; }
function RiskProfileForm({ profile, onChange, onSave, saving, needsCheck, pending, message, rejected }: {
  rejected: boolean;
  profile: Partial<RiskProfile>;
  onChange: (value: Partial<RiskProfile>) => void;
  onSave: () => void;
  saving: boolean;
  needsCheck: boolean;
  pending: boolean;
  message: string;
}) {
  const form = useRef<HTMLFormElement>(null);
  useEffect(() => {
    if (rejected) form.current?.querySelector<HTMLInputElement>('[aria-invalid="true"]')?.focus();
  }, [rejected]);
  const change = (key: keyof RiskProfile, value: string) => onChange({ ...profile, [key]: value === "" ? null : Number(value) });
  return (
    <form id="risk-preferences" ref={form} aria-describedby={message ? "profile-feedback" : undefined} style={formCard} onSubmit={event => {
      event.preventDefault();
      if (!saving && !needsCheck) onSave();
    }}>
      <p style={eyebrow}>Account Risk Profile</p>
      <p style={mutedText}>These preferences do not accept a commitment. Use your actual configured drawdown rule. TradePilot does not infer it from the advertised account size.</p>
      <div style={formGrid}>
        <Field rejected={rejected} label="Current account balance" value={profile.currentBalance} onChange={v=>change("currentBalance",v)} />
        <Field rejected={rejected} label="Failure / drawdown threshold" value={profile.failureThreshold} onChange={v=>change("failureThreshold",v)} />
        <Field rejected={rejected} label="Daily loss limit" value={profile.dailyLossLimit} onChange={v=>change("dailyLossLimit",v)} />
        <Field rejected={rejected} label="Planned risk per trade (1R)" value={profile.plannedRiskPerTrade} onChange={v=>change("plannedRiskPerTrade",v)} />
        <Field rejected={rejected} label="Personal maximum contracts" value={profile.personalMaxContracts} onChange={v=>change("personalMaxContracts",v)} integer />
        <Field rejected={rejected} label="Firm-permitted maximum contracts" value={profile.firmMaxContracts} onChange={v=>change("firmMaxContracts",v)} integer />
      </div>
      {message && <p id="profile-feedback">{message}</p>}
      <button type="submit" disabled={saving || needsCheck} style={button}>{pending ? "Saving..." : "Save risk profile"}</button>
    </form>
  );
}
function CommitmentForm({ commitment, date, onChange, onSave, saving }: { commitment: ProtectionCommitment | null; date:string; onChange:(value:ProtectionCommitment|null)=>void; onSave:()=>void; saving:boolean }) { const value=commitment ?? { effectiveSessionDate: date, source:"USER_CREATED", status:"DRAFT" } as ProtectionCommitment; const change=(key:keyof ProtectionCommitment, raw:string)=>onChange({...value,[key]:raw===""?null:Number(raw)}); return <div style={formGrid}><Field label="Maximum normalized exposure" value={value.maxNormalizedExposure} onChange={v=>change("maxNormalizedExposure",v)} /><Field label="Maximum attempts" value={value.maxAttempts} onChange={v=>change("maxAttempts",v)} integer /><Field label="Maximum session loss" value={value.maxSessionLoss} onChange={v=>change("maxSessionLoss",v)} /><Field label="Post-loss pause (minutes)" value={value.postLossPauseMinutes} onChange={v=>change("postLossPauseMinutes",v)} integer /><button type="button" style={button} disabled={saving} onClick={onSave}>{saving ? "Saving..." : "Save commitment"}</button></div>; }
function Field({ label: text, value, onChange, integer, rejected }: {
  label: string;
  value: unknown;
  onChange: (value: string) => void;
  integer?: boolean;
  rejected?: boolean;
}) {
  const errorId = useId();
  // Only diagnose this rejected draft against validateProfile. Commitment rules differ.
  const invalid = rejected && value != null && Number(value) <= 0;
  return <label style={{ ...label, display: "grid", gap: 8 }}>
    <span>{text}</span>
    <input aria-label={text} style={input} type="number" min="0" step={integer ? "1" : "0.01"}
      aria-invalid={invalid || undefined} aria-describedby={invalid ? errorId : undefined}
      value={value == null ? "" : String(value)} onChange={event => onChange(event.target.value)} />
    {invalid && <span id={errorId} style={{ color: "#fecaca", textTransform: "none", fontSize: 14, lineHeight: 1.4 }}>
      {text} must be {integer ? "at least 1" : "greater than zero"}.
    </span>}
  </label>;
}
function CommitmentSummary({ commitment }: { commitment: ProtectionCommitment }) { return <><div style={metricGrid}><Metric label="Max exposure (normalized units)" value={String(commitment.maxNormalizedExposure ?? "—")} /><Metric label="Max attempts" value={String(commitment.maxAttempts ?? "—")} /><Metric label="Session loss" value={money(commitment.maxSessionLoss)} /><Metric label="Post-loss pause" value={commitment.postLossPauseMinutes == null ? "—" : `${commitment.postLossPauseMinutes} min`} /></div>{additionalTerms(commitment).map(term => <p key={term} style={mutedText}>{term}</p>)}</>; }
function EvaluationResults({ evaluation }: { evaluation: CommitmentEvaluation | null }) { const [expanded, setExpanded] = useState<string | null>(null); if (!evaluation) return <p style={{ ...mutedText, marginTop: 14 }}>No evaluation has been recorded yet.</p>; if (!evaluation.available) return <p style={{ ...mutedText, marginTop: 14 }}>{evaluation.limitation ?? "No later eligible session is available yet."}</p>; return <section style={evaluationCard} aria-label="Commitment evaluation"><div style={header}><div><p style={eyebrow}>Historical evaluation</p><p style={mutedText}>Recorded against the accepted terms for this review. Current preferences and updated trades may differ.</p><strong>{humanize(evaluation.overallStatus)}</strong><p style={mutedText}>Trading date: {formatDate(evaluation.evaluatedSessionDate)} · {evaluation.evaluationVersion ?? "—"}</p></div><span role="status" style={statusStyle(evaluation.overallStatus)}>{humanize(evaluation.overallStatus)}</span></div>{evaluation.rules.map(result => <div key={result.rule} style={ruleCard}><div style={header}><strong>{humanize(result.rule)} — {humanize(result.status)}</strong><button type="button" style={linkButton} onClick={() => setExpanded(expanded === result.rule ? null : result.rule)} aria-expanded={expanded === result.rule}>{expanded === result.rule ? "Hide evidence" : "Show evidence"}</button></div><p style={mutedText}>Configured: {formatRuleValue(result.rule, result.configuredValue)} · Observed: {formatRuleValue(result.rule, result.observedValue)}</p>{expanded === result.rule && <p style={mutedText}>{result.message}</p>}</div>)}</section>; }
function Metric({ label: text, hint, value }: { label:string; hint?:string; value:string }) { return <div title={hint}><span style={{ ...mutedText, display:"block", fontSize:12 }}>{text}</span><strong style={{ color:"#f8fafc", display:"block", marginTop:4 }}>{value}</strong></div>; }
function errorMessage(cause: unknown, fallback: string) { if (typeof cause !== "object" || cause === null || !("response" in cause)) return fallback; const data = (cause as { response?: { data?: { message?: unknown } } }).response?.data; return typeof data?.message === "string" ? data.message : fallback; }
type RequestContext = { accountId: number; date: string; generation: number };
type EntitlementDenial = "SUBSCRIPTION_REQUIRED" | "FEATURE_DISABLED";
function entitlementDenial(cause: unknown): EntitlementDenial | null { if (typeof cause !== "object" || cause === null || !("response" in cause)) return null; const data = (cause as { response?: { status?: number; data?: { errorCode?: unknown; code?: unknown } } }).response?.data; const code = data?.errorCode ?? data?.code; return code === "SUBSCRIPTION_REQUIRED" || code === "FEATURE_DISABLED" ? code : null; }
function restrictedAccess(previous: AccountSurvivalAccess | null, denial: EntitlementDenial): AccountSurvivalAccess { const rolloutAvailable = denial === "SUBSCRIPTION_REQUIRED"; return { rolloutMode: previous?.rolloutMode ?? (rolloutAvailable ? "GENERAL_AVAILABILITY" : "DISABLED"), rolloutAvailable, premiumAccess: false, readOnly: true, upgradeRequired: rolloutAvailable, message: rolloutAvailable ? "Upgrade to Pro to create commitments and evaluations. Existing records remain read-only." : "Account Survival premium actions are not available in this release. Existing records remain read-only." }; }
const number=(value:unknown)=>{const parsed=Number(value??0);return Number.isFinite(parsed)?parsed:0;}; const money=(value:unknown)=>value==null?"—":new Intl.NumberFormat("en-US",{style:"currency",currency:"USD"}).format(number(value)); const humanize=(value:string)=>value.toLowerCase().replace(/_/g," ").replace(/\b\w/g,(letter: string)=>letter.toUpperCase()); const formatTime=(value?:string|null)=>value?value.replace("T", " "):"an unknown time"; const formatDate=(value?:string|null)=>value?new Intl.DateTimeFormat("en-US",{month:"short",day:"numeric",year:"numeric",timeZone:"UTC"}).format(new Date(`${value}T00:00:00Z`)):"—";
const elapsed=(seconds:number)=>seconds>=60?`${Math.floor(seconds/60)} min ${seconds%60}s`:`${seconds}s`; const accountNames=(accounts:string[])=>accounts.length>1?`${accounts.join(", ")} (${accounts.length} accounts)`:accounts[0]??"—";
const formatRuleValue=(rule:string,value?:string|null)=>{if(value==null||value==="")return "—";if(rule==="MAX_SESSION_LOSS")return money(value);if(rule==="MAX_NORMALIZED_EXPOSURE")return `${Number(value).toLocaleString("en-US")} contracts`;if(rule==="MAX_ATTEMPTS")return `${value} attempts`;if(rule==="POST_LOSS_PAUSE"||rule==="MIN_POST_LOSS_PAUSE")return `${value} min`;return value;};
const header={display:"flex",justifyContent:"space-between",gap:16,alignItems:"start",flexWrap:"wrap"} as const; const eyebrow={margin:0,color:"#5eead4",fontSize:12,fontWeight:800,textTransform:"uppercase" as const}; const metricGrid={display:"grid",gridTemplateColumns:"repeat(auto-fit, minmax(150px, 1fr))",gap:14,margin:"16px 0"}; const turningCard={marginTop:18,padding:16,border:"1px solid rgba(94,234,212,.22)",borderRadius:14,background:"rgba(15,23,42,.48)"}; const commitmentCard={marginTop:18,paddingTop:18,borderTop:"1px solid rgba(148,163,184,.2)"}; const formCard={marginTop:18,paddingTop:18,borderTop:"1px solid rgba(148,163,184,.2)"}; const evidence={marginTop:12,padding:14,borderRadius:12,background:"rgba(15,23,42,.6)"}; const evidenceCard={margin:"14px 0",padding:12,border:"1px solid rgba(94,234,212,.18)",borderRadius:10,background:"rgba(15,23,42,.4)"}; const evidenceSummary={display:"block",width:"100%",background:"transparent",border:0,padding:0,textAlign:"left" as const,cursor:"pointer",fontWeight:800,color:"#e2e8f0"}; const evaluationCard={marginTop:16,padding:14,border:"1px solid rgba(94,234,212,.22)",borderRadius:12,background:"rgba(15,23,42,.45)"}; const ruleCard={padding:"10px 0",borderTop:"1px solid rgba(148,163,184,.14)"}; const formGrid={display:"grid",gridTemplateColumns:"repeat(auto-fit,minmax(190px,1fr))",gap:12,alignItems:"end"}; const secondaryButton={...button,background:"rgba(15,23,42,.65)",border:"1px solid rgba(148,163,184,.3)",color:"#e2e8f0"}; const linkButton={background:"transparent",border:0,color:"#5eead4",padding:0,cursor:"pointer",fontWeight:700}; const statusStyle=(state:string)=>({padding:"6px 10px",borderRadius:999,border:"1px solid rgba(94,234,212,.4)",color:state==="ACCEPTED"||state==="NOT_EVALUABLE"?"#cbd5e1":state==="CRITICAL"||state==="BROKEN"?"#fda4af":state==="WATCH"||state==="FRAGILE"||state==="PARTIALLY_OBSERVED"?"#fde68a":"#99f6e4",fontSize:12,fontWeight:800});
const accessNotice={margin:"14px 0",padding:14,border:"1px solid rgba(251,191,36,.35)",borderRadius:12,background:"rgba(120,53,15,.18)",color:"#fde68a"};
