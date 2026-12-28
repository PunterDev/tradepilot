import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import DashboardKpiGrid from "./DashboardKpiGrid";

const today = "2026-12-20";
function day(tradeCount: number, assessedTrades: number, planFollowed: number, date = today) {
  return { date, tradeCount, assessedTrades, planFollowed, totalPnl: 0, cumulativePnl: 0,
    winningTrades: 0, losingTrades: 0, breakevenTrades: tradeCount, winRate: 0 };
}

describe("Recorded plan answers", () => {
  it.each([
    ["mixed", 5, 3, 2, "66.67%", "60%"],
    ["all followed", 3, 3, 3, "100%", "100%"],
    ["all broken", 3, 3, 0, "0%", "100%"],
    ["all unknown", 3, 0, 0, "Not assessed", "0%"],
    ["single positive", 10, 1, 1, "100%", "10%"],
    ["single negative", 10, 1, 0, "0%", "10%"],
    ["equal", 4, 4, 2, "50%", "100%"],
  ] as const)("shows %s", (_, total, assessed, followed, rate, coverage) => {
    render(<DashboardKpiGrid showPlan dailyPnl={[day(total, assessed, followed)]} today={today} />);
    const block = screen.getByRole("region", { name: "Plan assessment" });
    expect(block).toHaveTextContent("Plan adherence · " + rate);
    expect(block).toHaveTextContent("Assessment coverage · " + coverage + " · " + assessed + " of " + total);
    if (assessed) expect(block).toHaveTextContent(followed + " of " + assessed + " assessed");
    if (assessed < total) expect(block).toHaveTextContent((total - assessed) + " trades not assessed");
  });

  it("leaves empty periods unscored", () => {
    render(<DashboardKpiGrid showPlan dailyPnl={[]} today={today} />);
    expect(screen.getByText(/No saved trades/)).toBeVisible();
    expect(screen.queryByText(/Plan adherence/)).toBeNull();
  });

  it("combines counts and applies the selected period", () => {
    render(<DashboardKpiGrid showPlan dailyPnl={[day(2, 1, 1, "2026-12-19"), day(8, 4, 0)]} today={today} />);
    expect(screen.getByText("Plan adherence · 20%")).toBeVisible();
    fireEvent.change(screen.getByRole("combobox"), { target: { value: "today" } });
    expect(screen.getByText("Plan adherence · 0%")).toBeVisible();
    expect(screen.getByText(/4 of 8 assessed/)).toBeVisible();
  });
});
