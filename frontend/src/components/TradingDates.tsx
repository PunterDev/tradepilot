export default function TradingDates() {
  return (
    <details style={{ marginBlock: 12, color: "#cbd5e1", fontSize: 14, lineHeight: 1.5 }}>
      <summary style={{ cursor: "pointer", color: "#93c5fd" }}>How trading dates work</summary>
      <p>Totals use the saved trading date. An overnight trade can open or close on a different calendar day.</p>
      <p>Tradovate uses the exit date. Topstep uses TradeDay from the opening fill or the first fill date if absent.</p>
      <p>Entry and exit times follow the record. For session labels, TradePilot reads Tradovate Performance entries as Chicago time and Tradovate Dashboard entries as New York time. Other records may lack a time zone.
        Dashboard periods use New York for today. Your broker’s reset may differ.</p>
    </details>
  );
}
