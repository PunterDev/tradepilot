import { api } from "../api/axios";
import { refreshCredits } from "../api/generation";
import { useEffect, useRef, useState } from "react";
import {
  getAiTradeAnalysisStatus,
  startAiTradeAnalysisAsync,
} from "../api/aiTradeAnalysisApi";
import type {
  AiTradeAnalysisJobResponse,
  AiTradeAnalysisRequest,
  AiTradeAnalysisResponse,
  AiTradeAnalysisStatus,
} from "../types/ai";

const loadingSteps = [
  "Reading trade execution...",
  "Checking risk and discipline...",
  "Reviewing journal context...",
  "Analyzing chart screenshot if provided...",
  "Building improvement plan...",
];

function getJobId(job: AiTradeAnalysisJobResponse): number | undefined {
  return job.analysisId ?? job.reviewId ?? job.id;
}

function extractAnalysis(job: AiTradeAnalysisJobResponse): AiTradeAnalysisResponse | null {
  return job.analysis ?? job.review ?? null;
}

export function useAiTradeAnalysisPolling(tradeId: number) {
  const [readError, setReadError] = useState(false);
  const [readingSaved, setReadingSaved] = useState(true);
  const run = useRef(0);
  const [status, setStatus] = useState<AiTradeAnalysisStatus>("IDLE");
  const [analysis, setAnalysis] = useState<AiTradeAnalysisResponse | null>(null);
  const [error, setError] = useState("");
  const [loadingText, setLoadingText] = useState(loadingSteps[0]);
  const [retryCount, setRetryCount] = useState(0);
  const [cacheMessage, setCacheMessage] = useState("");

  const intervalRef = useRef<number | null>(null);
  const textIntervalRef = useRef<number | null>(null);
  const timeoutRef = useRef<number | null>(null);
  const lastRequestRef = useRef<AiTradeAnalysisRequest | null>(null);
  const lastChartImageRef = useRef<File | null>(null);

  const isLoading = status === "STARTING" || status === "POLLING";
  const isFailed = status === "FAILED";
  const isCompleted = status === "COMPLETED";
  const hasCachedReview = Boolean(analysis && isLoading);

  function clearTimers() {
    if (intervalRef.current) window.clearInterval(intervalRef.current);
    if (textIntervalRef.current) window.clearInterval(textIntervalRef.current);
    if (timeoutRef.current) window.clearTimeout(timeoutRef.current);

    intervalRef.current = null;
    textIntervalRef.current = null;
    timeoutRef.current = null;
  }

  function resetForNewRun() {
    clearTimers();
    setStatus("IDLE");
    setError("");
    setLoadingText(loadingSteps[0]);
    setRetryCount(0);
    setCacheMessage("");
  }

  async function start(request: AiTradeAnalysisRequest, chartImage?: File | null) {
    const id = ++run.current;
    const previousAnalysis = analysis;
    resetForNewRun();

    if (previousAnalysis) {
      setAnalysis(previousAnalysis);
      setCacheMessage("Showing previous analysis while TradePilot generates a refreshed version.");
    }

    lastRequestRef.current = request;
    lastChartImageRef.current = chartImage ?? null;

    try {
      setStatus("STARTING");

      const job = await startAiTradeAnalysisAsync({ request, chartImage, previousId: analysis?.id });
      if (id !== run.current) return;
      const jobId = getJobId(job);
      const immediateAnalysis = extractAnalysis(job);

      if (job.status === "COMPLETED" && immediateAnalysis?.summary) {
        setAnalysis(immediateAnalysis);
        setStatus("COMPLETED");
        setCacheMessage(job.message ?? "Cached AI analysis returned.");
        return;
      }

      if (!jobId) {
        throw new Error("AI analysis ID was not returned from backend.");
      }

      setStatus("POLLING");

      let stepIndex = 0;
      textIntervalRef.current = window.setInterval(() => {
        stepIndex = (stepIndex + 1) % loadingSteps.length;
        setLoadingText(loadingSteps[stepIndex]);
      }, 2500);

      timeoutRef.current = window.setTimeout(() => {
        clearTimers();
        setStatus("FAILED");
        ++run.current;
        setError("Status unknown. Reopen this trade and check your credits before retrying.");
      }, 90000);

      let checking = false;
      intervalRef.current = window.setInterval(async () => {
        if (checking || id !== run.current) return;
        checking = true;
        try {
          const latestJob = await getAiTradeAnalysisStatus(jobId);
          if (id !== run.current) return;
          const latestAnalysis = extractAnalysis(latestJob);

          if (latestJob.status === "COMPLETED" && latestAnalysis?.summary) {
            setAnalysis(latestAnalysis);
            clearTimers();
            refreshCredits();
            setStatus("COMPLETED");
            setCacheMessage("");
          }

          if (latestJob.status === "FAILED") {
            clearTimers();
            setStatus("FAILED");
            refreshCredits();
            setError("No analysis delivered. Check your credit balance before retrying.");
          }
        } catch (err) {
          if (id !== run.current) return;
          clearTimers();
          setStatus("FAILED");
          setError("Status unknown. Reopen this trade and check your credits before retrying.");
        } finally {
          checking = false;
        }
      }, 2000);
    } catch (err) {
      if (id !== run.current) return;
      clearTimers();
      setStatus("FAILED");
      setError(err instanceof Error ? err.message : "AI analysis failed.");
    }
  }

  function retry() {
    if (!lastRequestRef.current) return;
    setRetryCount((value) => value + 1);
    void start(lastRequestRef.current, lastChartImageRef.current);
  }

  useEffect(() => {
    const id = ++run.current;
    setReadError(false);
    setReadingSaved(true);
    setAnalysis(null);
    api.get<AiTradeAnalysisJobResponse | null>("/ai/trade-analysis/saved", { params: { tradeId } })
      .then(({ data }) => {
        if (run.current !== id) return;
        if (data && data.tradeId !== tradeId) throw new Error("Incorrect trade");
        if (data?.analysis) setAnalysis(data.analysis);
        setReadingSaved(false);
      })
      .catch(() => {
        if (run.current !== id) return;
        setReadingSaved(false);
        setStatus("FAILED");
        setReadError(true);
        setError("Saved analysis unavailable. Reopen this trade before generating.");
      });
    return () => { ++run.current; clearTimers(); };
  }, [tradeId]);

  return {
    readingSaved,
    status,
    analysis,
    readError,
    error,
    loadingText,
    retryCount,
    hasCachedReview,
    cacheMessage,
    isLoading,
    isFailed,
    isCompleted,
    start,
    retry,
    clear: resetForNewRun,
  };
}
