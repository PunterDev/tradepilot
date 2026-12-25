export const catalog = {
  size: {
    path: "/tools/futures-position-size-calculator", title: "Futures Position Size Calculator",
    description: "Find the maximum whole contracts that fit your stop distance, commissions and risk budget.",
    icon: "M3 20h18M5 16v-4h3v4zm6 0V8h3v8zm6 0V4h3v12z",
    formula: "Multiply the stop distance in points by the contract’s point value and add one round-trip commission. Divide your risk budget by that amount and round down to a whole contract.",
    example: "A five-point NQ stop risks 5 × $20 = $100 per contract. With a $200 budget and no commission, two contracts use the entire budget. Adding $2 per contract reduces the size to one.",
    faq: [
      ["How do I convert ticks to points?", "Multiply ticks by the instrument’s tick size. On NQ, 20 ticks × 0.25 points equals five points."],
      ["Is this a margin check?", "No. This estimate uses the stop and cost you enter. Broker margin requirements, gaps and slippage can change the capital needed or the actual loss."],
    ],
  },
  pnl: {
    path: "/tools/futures-profit-loss-calculator", title: "Futures Profit & Loss Calculator",
    description: "Convert a long or short price move into points, ticks and net profit or loss after commissions.",
    icon: "M3 4v16h18M6 15l5-6 4 3 6-8m-6 0h6v6",
    formula: "For a long trade, subtract entry from exit. For a short, subtract exit from entry. Multiply the signed move by point value and contracts, then subtract round-trip commissions for all contracts.",
    example: "Buying two NQ contracts at 20,000 and selling at 20,010 earns 10 points, or 40 ticks, per contract. Gross P&L is 10 × $20 × 2 = $400. A $3 round trip on each contract leaves $394.",
    faq: [
      ["Why can a short trade show a gain?", "A lower exit means you bought back the contracts for less than the sale price. A higher exit produces a loss."],
      ["Should I enter commission per side?", "Enter the total for entry and exit on one contract. If your broker charges $1.50 per side, enter $3."],
    ],
  },
  reward: {
    path: "/tools/risk-reward-calculator", title: "Risk-to-Reward Calculator",
    description: "Compare stop and target distances, estimate reward per dollar at risk and find your break-even win rate.",
    icon: "M12 3v18M5 21h14M3 7h18M6 7l-4 8h8L6 7m12 0-4 8h8l-4-8",
    formula: "Divide the target gain by the stop loss to express reward per unit of risk. For the net ratio, subtract round-trip fees from the gain and add them to the loss. Break-even win rate equals loss divided by the sum of gain and loss.",
    example: "For a long entry at 100, a stop at 95 risks 5 points and a target at 115 offers 15. The gross reward-to-risk ratio is 15 ÷ 5 = 3:1. Before costs, 5 ÷ 20 = 25% wins would break even.",
    faq: [
      ["Where do the stop and target go for a short?", "Place the stop above entry and the target below it to model a profitable move down."],
      ["Does the break-even rate predict my win rate?", "No. It assumes every trade exits at the specified target or stop. Partial exits and slippage change the result."],
    ],
  },
  drawdown: {
    path: "/tools/prop-firm-drawdown-calculator", title: "Prop Firm Drawdown Calculator",
    description: "Estimate the loss buffer under static or trailing rules and see what one more losing trade would leave.",
    icon: "M3 20h18M3 5l6 6 4-4 8 9m-6 0h6v-6",
    formula: "Subtract maximum drawdown from the starting balance for a static threshold. End-of-day trailing uses the highest closing balance. Intraday trailing uses the highest live account value. Neither trailing threshold rises above an optional cap. Subtract the threshold from the current tested value to get the buffer.",
    example: "A $52,000 closing high and $2,000 drawdown give a $50,000 threshold. At $51,200 you have $1,200 left. A $300 loss consumes 25% of that buffer and leaves $900 if the threshold stays fixed.",
    faq: [
      ["What is the difference between balance and equity?", "Balance reflects closed trades. Equity includes unrealized gains and losses. Use the current equity field if your provider checks open positions against the threshold."],
      ["Can the threshold move during a trade?", "An intraday peak can raise it even before a trade closes. The estimate holds the threshold fixed during the proposed loss. Check your provider’s rules for resets, payouts, caps and whether touching the limit is a breach."],
    ],
  },
  expectancy: {
    path: "/tools/trading-expectancy-calculator", title: "Trading Expectancy Calculator",
    description: "Use win rate and average trade outcomes to estimate net value per trade and hypothetical results over a series.",
    icon: "M3 19h18M3 12h18M6 12V5h4v7m4 0v4h4v-4M4 3h8",
  },
} as const;
export type Tool = keyof typeof catalog;
export type Planner = Exclude<Tool, "expectancy">;
export const tools = Object.keys(catalog) as Tool[];
