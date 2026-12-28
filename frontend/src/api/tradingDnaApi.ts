import { generate } from "./generation";
import { api } from "./axios";
import type { TradingDnaResponse } from "../types/tradingDna";

export type TradingDnaParams = {
  accountId?: number;
  days?: number;
  includeAllAccounts?: boolean;
  forceRefresh?: boolean;
  previousId?: number;
};

export async function getTradingDna(
  params: TradingDnaParams
): Promise<TradingDnaResponse> {
  const requestParams: TradingDnaParams = {
    days: params.days,
    forceRefresh: params.forceRefresh,
  };

  if (params.includeAllAccounts) {
    requestParams.includeAllAccounts = true;
  } else if (Number.isFinite(params.accountId)) {
    requestParams.accountId = params.accountId;
    requestParams.includeAllAccounts = false;
  }

  if (params.forceRefresh) {
    const { accountId, days, includeAllAccounts } = requestParams;
    return (await generate<TradingDnaResponse>("TRADING_DNA", "/ai/trading-dna/generate",
      { accountId, days, includeAllAccounts }, params.previousId)).data;
  }

  const response = await api.get<TradingDnaResponse>("/ai/trading-dna", {
    params: requestParams,
  });
  return response.data;
}
