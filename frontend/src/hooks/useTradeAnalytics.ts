import type { SelectedAccountId } from "../types/dashboard";
import { useEffect, useState } from "react";
import {
    getBehavioralInsights,
    getFridayOpexAnalytics,
    getHeatmapAnalytics,
    getSessionAnalytics,
} from "../api/analyticsApi";
import type {
    BehavioralInsightDto,
    FridayOpexAnalyticsResponse,
    HeatmapCellDto,
    SessionPerformanceDto,
} from "../types/analytics";

export function useTradeAnalytics(selection: SelectedAccountId) {
    const [fridayOpex, setFridayOpex] =
        useState<FridayOpexAnalyticsResponse | null>(null);
    const [sessions, setSessions] = useState<SessionPerformanceDto[]>([]);
    const [heatmap, setHeatmap] = useState<HeatmapCellDto[]>([]);
    const [insights, setInsights] = useState<BehavioralInsightDto[]>([]);

    const [loading, setLoading] = useState(true);
    const [error, setError] = useState("");

    const [refresh, setRefresh] = useState(0);
    useEffect(() => {
        const controller = new AbortController();
        const { signal } = controller;
        setLoading(true);
        setError("");
        setFridayOpex(null);
        setSessions([]);
        setHeatmap([]);
        setInsights([]);
        if (!selection) {
            setLoading(false);
            return;
        }
        const id = selection === "ALL" ? undefined : selection;
        Promise.all([
            getFridayOpexAnalytics(id, signal),
            getSessionAnalytics(id, signal),
            getHeatmapAnalytics(id, signal),
            getBehavioralInsights(id, signal),
        ]).then(([friday, sessions, heatmap, insights]) => {
            if (signal.aborted) return;
            setFridayOpex(friday);
            setSessions(sessions);
            setHeatmap(heatmap);
            setInsights(insights);
        }).catch(() => {
            if (!signal.aborted) setError("Failed to load trade analytics.");
        }).finally(() => {
            if (!signal.aborted) setLoading(false);
        });
        return () => controller.abort();
    }, [selection, refresh]);

    return {
        fridayOpex,
        sessions,
        heatmap,
        insights,
        loading,
        error,
        reload: () => setRefresh(value => value + 1),
    };
}