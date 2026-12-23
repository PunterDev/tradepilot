import { useLayoutEffect, useRef, useState } from "react";
import { getJournalByDate, saveJournal, type JournalRequest } from "../api/journalApi";
import type { SelectedAccountId } from "../types/dashboard";
import { useJournalDrafts, type DayDraft as Draft } from "./journalDrafts";

type RecordState = { id: number; updatedAt: string } & JournalRequest;
type Status = "loading" | "failed" | "new" | "existing" | "saving" | "saved" | "conflict" | "uncertain";
const empty: Draft = { mood: "Focused", setupQuality: "Good", mistakes: "", lessonLearned: "", notes: "" };

function checked(value: { accountId: number | null; date: string; revision: string; entry: RecordState | null },
                 accountId: number | null, date: string) {
  if (value.accountId !== accountId || value.date !== date || !/^[a-f0-9]{64}$/.test(value.revision)) {
    throw new Error("Unverified journal scope");
  }
  const row = value.entry;
  if (row === null) return value;
  if (!row || row.journalDate !== date || row.accountId !== accountId || !Number.isSafeInteger(row.id) || row.id <= 0 ||
      !row.updatedAt || typeof row.updatedAt !== "string" ||
      Object.keys(empty).some(k => !(k in row) || (row[k as keyof Draft] !== null && typeof row[k as keyof Draft] !== "string"))) {
    throw new Error("Unexpected journal response");
  }
  return value;
}

export function useDayJournal(account: SelectedAccountId, date: string | null) {
  const accountId = account === "ALL" ? null : account;
  const key = `${account}/${date}`;
  const { day: drafts, writing } = useJournalDrafts();
  const request = useRef(0);
  const [loadedRequest, setLoadedRequest] = useState(0);
  const [attempt, retry] = useState(0);
  const [status, setStatus] = useState<Status>("loading");
  const [draft, setDraft] = useState(empty);
  const [base, setBase] = useState<RecordState | null>(null);
  const [revision, setRevision] = useState("");
  const editable = status === "existing" || status === "new" || status === "saved";

  useLayoutEffect(() => {
    const id = ++request.current;
    setBase(null);
    setDraft(drafts.get(key)?.draft ?? empty);
    setStatus("loading");
    if (!date || accountId === "") return;
    getJournalByDate(accountId, date).then(value => {
      if (id !== request.current) return;
      const { entry: row, revision } = checked(value, accountId, date);
      setRevision(revision);
      const pending = drafts.get(key);
      setLoadedRequest(id);
      setBase(row);
      setDraft(pending?.draft ?? (row ? {
        mood: row.mood ?? empty.mood, setupQuality: row.setupQuality ?? empty.setupQuality,
        mistakes: row.mistakes ?? "", lessonLearned: row.lessonLearned ?? "", notes: row.notes ?? "",
      } : empty));
      setStatus(pending && pending.revision !== revision ? "conflict" : row ? "existing" : "new");
    }).catch(() => { if (id === request.current) setStatus("failed"); });
    return () => { ++request.current; };
  }, [accountId, date, key, attempt, drafts]);

  function edit(field: keyof Draft, value: string) {
    if (!editable || loadedRequest !== request.current) return;
    const next = { ...draft, [field]: value };
    drafts.set(key, { draft: next, revision });
    setDraft(next);
    setStatus(base ? "existing" : "new");
  }

  async function save() {
    if (!editable || loadedRequest !== request.current || !date || accountId === "" || writing.has(key)) return;
    const id = request.current;
    drafts.set(key, { draft, revision });
    writing.add(key);
    setStatus("saving");
    try {
      const { entry: row, revision: savedRevision } = checked(await saveJournal({
        ...draft, accountId, journalDate: date, expectedId: base?.id, expectedUpdatedAt: base?.updatedAt,
      }, revision), accountId, date);
      if (!row || (base && row.id !== base.id) || (!base && savedRevision === revision) ||
          Object.keys(draft).some(k => draft[k as keyof Draft] !== row[k as keyof Draft])) {
        throw new Error("Save not confirmed");
      }
      if (drafts.get(key)?.draft === draft) drafts.delete(key);
      if (id !== request.current) return;
      setRevision(savedRevision);
      setBase(row);
      setStatus("saved");
    } catch (error) {
      if (id === request.current) setStatus((error as { response?: { status: number } })?.response?.status === 409
        ? "conflict" : "uncertain");
    } finally {
      writing.delete(key);
    }
  }

  function reload() {
    if (status === "conflict") drafts.delete(key);
    retry(v => v + 1);
  }

  return { status, draft, edit, save, reload, editable };
}
