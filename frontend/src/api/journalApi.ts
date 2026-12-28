import { api } from "./axios";

export type JournalRequest = {
  expectedId?: number;
  expectedUpdatedAt?: string;
  accountId: number | null;
  journalDate: string;
  mood: string;
  setupQuality: string;
  mistakes: string;
  lessonLearned: string;
  notes: string;
};

export async function saveJournal(journal: JournalRequest, revision: string) {
  const res = await api.post("/journals/day", { journal, revision });
  if (res.status !== 200) throw new Error("Unconfirmed journal save");
  return res.data;
}

export async function getJournalByDate(accountId: number | null, date: string) {
  const res = await api.get("/journals/day", { params: { accountId, date } });
  if (res.status !== 200) throw new Error("Unconfirmed journal state");
  return res.data;
}
