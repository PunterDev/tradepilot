import { generate } from "./generation";
import { api } from "./axios";
import type { LeakDetectorResponse } from "../types/leakDetectorTypes";

export function getLeakDetector(accountId: number) {
  return api
    .get<LeakDetectorResponse>(`/ai/leak-detector?accountId=${accountId}`)
    .then((res) => res.data);
}

export function regenerateLeakDetector(accountId: number, previousId?: number) {
  return generate<LeakDetectorResponse>("AI_LEAK_DETECTOR", "/ai/leak-detector/regenerate", { accountId }, previousId)
    .then((res) => res.data);
}
