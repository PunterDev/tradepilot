// CME Group outright futures. Spreads and options can use different increments.
function contract(name: string, category: string, pointValue: number, tickSize: number, tickValue: number, market: string) {
  return { name, category, pointValue, tickSize, tickValue, specs: `https://www.cmegroup.com/markets/${market}/specs` };
}

export const instruments = {
  ES: contract("E-mini S&P 500", "Equity index", 50, 0.25, 12.5, "equities/sp/e-mini-sandp500"),
  MES: contract("Micro S&P 500", "Equity index", 5, 0.25, 1.25, "equities/sp/micro-e-mini-sandp-500"),
  NQ: contract("E-mini Nasdaq-100", "Equity index", 20, 0.25, 5, "equities/nasdaq/e-mini-nasdaq-100"),
  MNQ: contract("Micro Nasdaq-100", "Equity index", 2, 0.25, 0.5, "equities/nasdaq/micro-e-mini-nasdaq-100"),
  YM: contract("E-mini Dow", "Equity index", 5, 1, 5, "equities/dow-jones/e-mini-dow"),
  MYM: contract("Micro Dow", "Equity index", 0.5, 1, 0.5, "equities/dow-jones/micro-e-mini-dow"),
  RTY: contract("E-mini Russell 2000", "Equity index", 50, 0.1, 5, "equities/russell/e-mini-russell-2000"),
  M2K: contract("Micro Russell 2000", "Equity index", 5, 0.1, 0.5, "equities/russell/micro-e-mini-russell-2000"),
  CL: contract("WTI Crude Oil", "Energy", 1000, 0.01, 10, "energy/crude-oil/light-sweet-crude"),
  MCL: contract("Micro WTI Crude Oil", "Energy", 100, 0.01, 1, "energy/crude-oil/micro-wti-crude-oil"),
  GC: contract("Gold", "Metals", 100, 0.1, 10, "metals/precious/gold"),
  MGC: contract("Micro Gold", "Metals", 10, 0.1, 1, "metals/precious/e-micro-gold"),
} as const;

export type SymbolCode = keyof typeof instruments;
