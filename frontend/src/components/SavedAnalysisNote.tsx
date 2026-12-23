/** Only show an explicit review generation time. Snapshot edits are not generation events. */
export default function SavedAnalysisNote({ generatedAt }: { generatedAt?: string }) {
  return (
    <p style={{ color: "#cbd5e1", fontSize: 13, lineHeight: 1.5, margin: "8px 0", overflowWrap: "anywhere" }}>
      <strong>Previously generated analysis</strong>
      {generatedAt && <time dateTime={generatedAt}> · {generatedAt.replace("T", " ")}</time>}
      <br />This commentary reflects the saved review. Current metrics may differ.
    </p>
  );
}

export function CoachCoverage({ summary }: { summary?: string }) {
  if (!summary) return null;
  try {
    const { totalTrades, unpricedTrades } = JSON.parse(summary);
    if (Number.isInteger(totalTrades) && Number.isInteger(unpricedTrades) &&
        unpricedTrades > 0 && unpricedTrades <= totalTrades) {
      return <p role="status">{totalTrades - unpricedTrades} of {totalTrades} trades priced. Metrics use recorded results only.</p>;
    }
  } catch {
    // Older reports may not include structured coverage.
  }
  return null;
}
