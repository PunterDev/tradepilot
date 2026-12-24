import { validBalance } from "../api/generation";
import { useRef } from "react";
import { useEffect, useState } from "react";
import { getBillingUsage } from "../api/billingApi";
import type { BillingUsage } from "../types/billing";

export function useBillingUsage(enabled = true) {
  const [usage, setUsage] = useState<BillingUsage | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");

  const revision = useRef(0);
  async function reload() {
    if (!enabled) return;
    const id = ++revision.current;
    setLoading(true);
    setError("");
    try {
      const next = await getBillingUsage();
      if (!validBalance(next)) throw new Error("Incomplete balance");
      if (revision.current === id) setUsage(next);
    } catch {
      if (revision.current !== id) return;
      setUsage(null);
      setError("Failed to load billing usage.");
    } finally {
      if (revision.current === id) setLoading(false);
    }
  }

  useEffect(() => {
    const update = () => void reload();
    update();
    window.addEventListener("tradepilot:credits-changed", update);
    return () => {
      ++revision.current;
      window.removeEventListener("tradepilot:credits-changed", update);
    };
  }, [enabled]);

  return { usage, loading, error, reload };
}
