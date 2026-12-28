import { useEffect, useLayoutEffect, useRef, useState } from "react";
import { getWeeklyCoach, generateWeeklyCoach, generateWeeklyCoachPreview } from "../api/coachApi";
import { getExecutionWeeklyFocus, type WeeklyExecutionFocus } from "../api/executionApi";
import type { CoachSnapshot } from "../types/coachTypes";
import { coachLimitMessage, isLimitReachedError, type CoachLimitState } from "./coachLimitHandling";

const WEEKLY_LIMIT_FALLBACK =
  "Weekly Coach limit reached. No cached coach snapshot is available for this week.";

function addDays(date: string, days: number) {
  const d = new Date(date);
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

export function useWeeklyCoach(accountId?: number, weekStart?: string, previewAvailable = false, loadEnabled = true, executionEnabled = false) {
  const request = useRef(0);
  const [data, setData] = useState<CoachSnapshot | null>(null);
  const [loading, setLoading] = useState(false);
  const [generating, setGenerating] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [executionFocus, setExecutionFocus] = useState<WeeklyExecutionFocus | null>(null);
  const [limitState, setLimitState] = useState<CoachLimitState>({
    limitReached: false,
    message: "",
    hasCachedSnapshot: false,
  });
  const hasCurrentCachedSnapshot = Boolean(
    data && data.accountId === accountId && data.periodStart === weekStart
  );

  async function load() {
    if (!loadEnabled || !accountId || !weekStart) return;

    const id = ++request.current;
    setGenerating(false);
    setLoading(true);
    setError(null);
    setLimitState({ limitReached: false, message: "", hasCachedSnapshot: false });

    try {
      const snapshot = await getWeeklyCoach(accountId, weekStart);
      if (id !== request.current) return;
      if (snapshot.accountId !== accountId || snapshot.periodStart !== weekStart) throw new Error("Coach scope mismatch");
      if (data?.status === "PENDING" || data?.status === "PROCESSING") {
        if (snapshot.status === "COMPLETED" || snapshot.status === "FAILED") window.dispatchEvent(new Event("tradepilot:credits-changed"));
      }
      setData(snapshot);
      if (executionEnabled) {
        getExecutionWeeklyFocus(accountId)
          .then(focus => { if (id === request.current) setExecutionFocus(focus); })
          .catch(() => { if (id === request.current) setExecutionFocus(null); });
      } else {
        setExecutionFocus(null);
      }
    } catch (e) {
      if (id !== request.current) return;
      if (isLimitReachedError(e)) {
        setLimitState({
          limitReached: true,
          message: hasCurrentCachedSnapshot
            ? "Limit reached. Showing cached Weekly Coach snapshot."
            : coachLimitMessage(e, WEEKLY_LIMIT_FALLBACK),
          hasCachedSnapshot: hasCurrentCachedSnapshot,
        });
        console.info("Weekly Coach limit reached.", { accountId, weekStart, hasCachedSnapshot: hasCurrentCachedSnapshot });
        return;
      }
      console.error(e);
      setError("Unable to load Weekly Coach right now. Please try again.");
    } finally {
      if (id === request.current) setLoading(false);
    }
  }

  async function regenerate() {
    if (!accountId || !weekStart) return;

    const id = ++request.current;
    setLoading(false);
    setGenerating(true);
    setError(null);
    setLimitState({ limitReached: false, message: "", hasCachedSnapshot: false });

    try {
      const snapshot = await generateWeeklyCoach({
        accountId,
        periodStart: weekStart,
        periodEnd: addDays(weekStart, 6),
        forceRefresh: Boolean(data?.aiResponseJson),
        previousId: data?.aiResponseJson ? data.id : undefined,
      });

      if (id !== request.current) return;
      if (snapshot.accountId !== accountId || snapshot.periodStart !== weekStart) throw new Error("Coach scope mismatch");
      setData(snapshot);
      if (executionEnabled) {
        getExecutionWeeklyFocus(accountId)
          .then(focus => { if (id === request.current) setExecutionFocus(focus); })
          .catch(() => { if (id === request.current) setExecutionFocus(null); });
      } else {
        setExecutionFocus(null);
      }
    } catch (e) {
      if (id !== request.current) return;
      if (isLimitReachedError(e)) {
        setLimitState({
          limitReached: true,
          message: hasCurrentCachedSnapshot
            ? "Limit reached. Showing cached Weekly Coach snapshot."
            : coachLimitMessage(e, WEEKLY_LIMIT_FALLBACK),
          hasCachedSnapshot: hasCurrentCachedSnapshot,
        });
        console.info("Weekly Coach limit reached.", { accountId, weekStart, hasCachedSnapshot: hasCurrentCachedSnapshot });
        return;
      }
      console.error(e);
      setError("Unable to load Weekly Coach right now. Please try again.");
    } finally {
      if (id === request.current) setGenerating(false);
    }
  }

  async function generatePreview() {
    if (!accountId || !weekStart || !previewAvailable) return;

    const id = ++request.current;
    setLoading(false);
    setGenerating(true);
    setError(null);
    setLimitState({ limitReached: false, message: "", hasCachedSnapshot: false });

    try {
      const snapshot = await generateWeeklyCoachPreview({
        accountId,
        periodStart: weekStart,
        periodEnd: addDays(weekStart, 6),
        forceRefresh: true,
      });

      if (id !== request.current) return;
      if (snapshot.accountId !== accountId || snapshot.periodStart !== weekStart) throw new Error("Coach scope mismatch");
      setData(snapshot);
      if (executionEnabled) {
        getExecutionWeeklyFocus(accountId)
          .then(focus => { if (id === request.current) setExecutionFocus(focus); })
          .catch(() => { if (id === request.current) setExecutionFocus(null); });
      } else {
        setExecutionFocus(null);
      }
    } catch (e) {
      if (id !== request.current) return;
      console.error(e);
      setError("Unable to start the Weekly Coach preview right now. Please try again.");
    } finally {
      if (id === request.current) setGenerating(false);
    }
  }

  useEffect(() => {
    if (!executionEnabled) {
      setExecutionFocus(null);
    }
  }, [executionEnabled]);

  useLayoutEffect(() => {
    setData(null);
    setLoading(false);
    setGenerating(false);
    setError(null);
    setLimitState({ limitReached: false, message: "", hasCachedSnapshot: false });
    setExecutionFocus(null);
    void load();
    return () => { ++request.current; };
  }, [accountId, weekStart, loadEnabled, executionEnabled]);

  useEffect(() => {
    if (!data || loading || generating) return;

    if (data.status !== "PENDING" && data.status !== "PROCESSING") return;

    const interval = window.setInterval(() => {
      load();
    }, 2500);

    return () => window.clearInterval(interval);
  }, [loading, generating, data?.status, accountId, weekStart, loadEnabled]);

  return {
    data,
    loading,
    generating,
    error,
    limitReached: limitState.limitReached,
    limitMessage: limitState.message,
    hasCachedSnapshot: limitState.hasCachedSnapshot,
    executionFocus,
    reload: load,
    regenerate,
    generatePreview,
  };
}
