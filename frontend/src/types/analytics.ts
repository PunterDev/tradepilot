export interface AnalyticsMetricDto {
    tradeCount: number;
    totalPnl: number | null;
    winRate: number | null;
    avgPnl: number | null;
    avgWin: number | null;
    avgLoss: number | null;
  }
  
  export interface FridayOpexAnalyticsResponse {
    allFridays: AnalyticsMetricDto;
    opexFridays: AnalyticsMetricDto;
    nonOpexFridays: AnalyticsMetricDto;
    insight: string;
  }
  
  export interface SessionPerformanceDto {
    session: string;
    tradeCount: number;
    totalPnl: number | null;
    winRate: number | null;
    avgPnl: number | null;
  }
  
  export interface HeatmapCellDto {
    dayOfWeek: string;
    session: string;
    sessionBucket?: string;
    exampleTradeId?: number;
    tradeCount: number;
    wins?: number;
    losses?: number;
    totalPnl: number | null;
    pnl?: number;
    winRate: number | null;
  }
  
  export interface BehavioralInsightDto {
    type: string;
    severity: "LOW" | "MEDIUM" | "HIGH" | string;
    title: string;
    message: string;
  }
