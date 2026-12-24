import { useEffect, useRef, useState } from "react";
import {
    getAiTradeReviewStatus,
    startAiTradeReviewAsync,
} from "../api/aiApi";
import type {
    AiTradeReviewRequest,
    AiTradeReviewResponse,
} from "../types/ai";

type PollingState = "IDLE" | "STARTING" | "POLLING" | "COMPLETED" | "FAILED";

type AiTradeReviewJobResponse = {
    reviewId?: number;
    tradeId?: number;
    status?: "PENDING" | "COMPLETED" | "FAILED" | string;
    review?: AiTradeReviewResponse | null;
    message?: string;
    errorMessage?: string;
};

type StartOptions = {
    forceRefresh?: boolean;
};

const loadingSteps = [
    "Analyzing trade execution...",
    "Reviewing discipline and risk...",
    "Finding repeated mistakes...",
    "Generating improvement plan...",
];


const POLL_INTERVAL_MS = 2_000;
const LOADING_TEXT_INTERVAL_MS = 2_500;
const MAX_POLL_ATTEMPTS = 45; // about 90 seconds
const MAX_STATUS_RETRIES = 2;

function normalizeReviewResponse(
    response: AiTradeReviewResponse | AiTradeReviewJobResponse | null | undefined
): AiTradeReviewResponse | null {
    if (!response) return null;

    const maybeJob = response as AiTradeReviewJobResponse;

    if (maybeJob.review) {
        return {
            ...maybeJob.review,
            id: (maybeJob.review as any).id ?? maybeJob.reviewId,
            tradeId: maybeJob.review.tradeId ?? maybeJob.tradeId,
            status: maybeJob.review.status ?? maybeJob.status,
            errorMessage: maybeJob.review.errorMessage ?? maybeJob.errorMessage,
        } as AiTradeReviewResponse;
    }

    return "summary" in response && response.summary ? response as AiTradeReviewResponse : null;
}

function getReviewId(response: AiTradeReviewResponse | AiTradeReviewJobResponse) {
    return (response as any).id ?? (response as AiTradeReviewJobResponse).reviewId;
}

function getResponseStatus(response: AiTradeReviewResponse | AiTradeReviewJobResponse) {
    return (response as any).status ?? (response as AiTradeReviewJobResponse).review?.status;
}

export function useAiReviewPolling() {
    const [status, setStatus] = useState<PollingState>("IDLE");
    const [review, setReview] = useState<AiTradeReviewResponse | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [loadingText, setLoadingText] = useState(loadingSteps[0]);
    const [retryCount, setRetryCount] = useState(0);
    const [hasCachedReview, setHasCachedReview] = useState(false);
    const [cacheMessage, setCacheMessage] = useState<string | null>(null);

    const intervalRef = useRef<number | null>(null);
    const textIntervalRef = useRef<number | null>(null);
    const lastRequestRef = useRef<AiTradeReviewRequest | null>(null);
    const pollAttemptsRef = useRef(0);
    const statusRetryRef = useRef(0);
    const run = useRef(0);

    const clearTimers = () => {
        if (intervalRef.current) window.clearInterval(intervalRef.current);
        if (textIntervalRef.current) window.clearInterval(textIntervalRef.current);

        intervalRef.current = null;
        textIntervalRef.current = null;
    };

    const reset = () => {
        clearTimers();
        setStatus("IDLE");
        setReview(null);
        setError(null);
        setLoadingText(loadingSteps[0]);
        setRetryCount(0);
        setHasCachedReview(false);
        setCacheMessage(null);
        pollAttemptsRef.current = 0;
        statusRetryRef.current = 0;
        ++run.current;
        lastRequestRef.current = null;
    };

    const start = async (
        request: AiTradeReviewRequest,
        options: StartOptions = {}
    ) => {
        clearTimers();

        lastRequestRef.current = request;
        pollAttemptsRef.current = 0;
        statusRetryRef.current = 0;
        setError(null);
        setLoadingText(loadingSteps[0]);

        // Only the authenticated server may supply a prior report.
        const id = ++run.current;
        setHasCachedReview(Boolean(review));
        setCacheMessage(null);
        try {
            setStatus("STARTING");

            const pendingReview = await startAiTradeReviewAsync(
                options.forceRefresh ? { ...request, forceRefresh: true } : request
            );
            if (id !== run.current) return;
            const reviewId = getReviewId(pendingReview as any);

            if (!reviewId) {
                throw new Error("Review ID was not returned from backend.");
            }

            const normalizedPendingReview = normalizeReviewResponse(pendingReview as any);
            if (normalizedPendingReview && pendingReview.status === "COMPLETED") {
                setReview(normalizedPendingReview);
            }

            setStatus("POLLING");

            let stepIndex = 0;

            textIntervalRef.current = window.setInterval(() => {
                stepIndex = (stepIndex + 1) % loadingSteps.length;
                setLoadingText(loadingSteps[stepIndex]);
            }, LOADING_TEXT_INTERVAL_MS);

            let checking = false;
            const pollStatus = async () => {
                if (checking || id !== run.current) return;
                checking = true;
                try {
                    pollAttemptsRef.current += 1;

                    const latestResponse = await getAiTradeReviewStatus(reviewId);
                    if (id !== run.current) return;
                    const latestReview = normalizeReviewResponse(latestResponse as any);
                    const latestStatus = getResponseStatus(latestResponse as any);

                    statusRetryRef.current = 0;

                    if (latestStatus === "COMPLETED" && latestReview?.summary) {
                        setReview(latestReview);
                        clearTimers();
                        setStatus("COMPLETED");
                        setHasCachedReview(false);
                        setCacheMessage("Review updated.");

                        window.dispatchEvent(new Event("tradepilot:credits-changed"));
                        return;
                    }

                    if (latestStatus === "FAILED" || latestReview?.status === "FAILED") {
                        clearTimers();
                        setStatus("FAILED");
                        window.dispatchEvent(new Event("tradepilot:credits-changed"));
                        setError("No review delivered. Check the updated credit balance before retrying.");
                        return;
                    }

                    if (pollAttemptsRef.current >= MAX_POLL_ATTEMPTS) {
                        clearTimers();
                        setStatus("FAILED");
                        setError("Review status unknown. Reopen this trade and check your credits before retrying.");
                    }
                } catch {
                    if (id !== run.current) return;
                    statusRetryRef.current += 1;

                    if (statusRetryRef.current <= MAX_STATUS_RETRIES) {
                        setRetryCount(statusRetryRef.current);
                        setLoadingText(`Temporary connection issue. Retrying ${statusRetryRef.current}/${MAX_STATUS_RETRIES}...`);
                        return;
                    }

                    clearTimers();
                    setStatus("FAILED");
                    setError("Review status unknown. Reopen this trade and check your credits before retrying.");
                } finally {
                    checking = false;
                }
            };

            intervalRef.current = window.setInterval(pollStatus, POLL_INTERVAL_MS);
            await pollStatus();
        } catch (err) {
            if (id !== run.current) return;
            clearTimers();
            setStatus("FAILED");
            setError(err instanceof Error ? err.message : "AI review failed.");
        }
    };

    const retry = () => {
        if (!lastRequestRef.current) return;
        setRetryCount((current) => current + 1);
        start(lastRequestRef.current, { forceRefresh: true });
    };

    useEffect(() => {
        return () => { ++run.current; clearTimers(); };
    }, []);

    return {
        status,
        review,
        error,
        loadingText,
        retryCount,
        hasCachedReview,
        cacheMessage,
        isLoading: status === "STARTING" || status === "POLLING",
        isCompleted: status === "COMPLETED",
        isFailed: status === "FAILED",
        start,
        retry,
        reset,
    };
}
