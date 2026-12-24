import { render, screen } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import type { CoachSnapshot } from "../types/coachTypes";
import { DailyCoachCard } from "./DailyCoachCard";
import { WeeklyCoachCard } from "./WeeklyCoachCard";

for (const Card of [DailyCoachCard, WeeklyCoachCard]) {
  it(`${Card.name} avoids advice or an unsupported refund promise on failure`, () => {
    const onRegenerate = vi.fn();
    const snapshot = { status: "FAILED" } as CoachSnapshot;
    render(<Card {...{ snapshot, onRegenerate }} loading={false} generating={false} remaining={10} />);
    expect(screen.getByRole("alert")).toHaveTextContent(/check your credit balance/i);
    expect(screen.queryByText(/restored|previously generated|wait for clean confirmation/i)).toBeNull();
    expect(onRegenerate).not.toHaveBeenCalled();
  });

  it(`${Card.name} retains earlier analysis and shows the server's failed refresh notice`, () => {
    const onRegenerate = vi.fn();
    const snapshot = {
      status: "FAILED", errorMessage: "Your credits were restored. Showing your earlier report.",
      aiResponseJson: JSON.stringify({ headline: "Protect the opening range." }),
    } as CoachSnapshot;
    render(<Card {...{ snapshot, onRegenerate }} loading={false} generating={false} remaining={10} />);
    expect(screen.getByRole("alert")).toHaveTextContent(snapshot.errorMessage!);
    expect(screen.getByText("Previously generated analysis")).toBeInTheDocument();
    expect(screen.getAllByText("Protect the opening range.").length).toBeGreaterThan(0);
    expect(onRegenerate).not.toHaveBeenCalled();
  });
}
