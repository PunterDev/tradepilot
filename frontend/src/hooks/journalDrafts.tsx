import { createContext, useContext, useState, type ReactNode } from "react";
import type { JournalRequest } from "../api/journalApi";

export type DayDraft = Pick<JournalRequest, "mood" | "setupQuality" | "mistakes" | "lessonLearned" | "notes">;
export type TradeDraft = { setup: string; confidence: string; emotion: string; notes: string };
type Pending<T> = { draft: T; revision: string };

function createStore() {
  return {
    day: new Map<string, Pending<DayDraft>>(),
    trade: new Map<number, Pending<TradeDraft>>(),
    writing: new Set<string>(),
  };
}

// One store per authenticated session. No browser storage or cross-user reuse.
const Drafts = createContext<ReturnType<typeof createStore> | null>(null);

export function JournalDrafts({ children }: { children: ReactNode }) {
  const [store] = useState(createStore);
  return <Drafts.Provider value={store}>{children}</Drafts.Provider>;
}

export function useJournalDrafts() {
  const current = useContext(Drafts);
  const [local] = useState(createStore);
  return current ?? local;
}
