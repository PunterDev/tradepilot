import { useEffect, useRef } from "react";
import { Link } from "react-router-dom";
import { activationAwareCtaDestination, activationSourceForPublicPath } from "../../../utils/activationRedirect";
import { trackSeoToolCtaClick, trackSeoToolEvent } from "../../../utils/seoAttribution";
import { catalog, tools, type Tool } from "./catalog";
import "./tools.css";

function toolId(tool: Tool) {
  return catalog[tool].path.slice("/tools/".length).replace(/-/g, "_");
}

export function useToolEvents(tool: Tool, used: boolean) {
  const viewed = useRef(false);
  const recorded = useRef(false);
  useEffect(() => {
    if (!viewed.current) {
      viewed.current = true;
      trackSeoToolEvent("tool_page_view", catalog[tool].path, toolId(tool));
      trackSeoToolEvent("public_calculator_viewed", catalog[tool].path, toolId(tool));
    }
    if (used && !recorded.current) {
      recorded.current = true;
      trackSeoToolEvent("public_calculator_used", catalog[tool].path, toolId(tool));
    }
  }, [tool, used]);
}

export function ToolCta({ tool }: { tool: Tool }) {
  const { path } = catalog[tool];
  const destination = activationAwareCtaDestination(activationSourceForPublicPath(path) ?? "");
  return <aside className="tool-cta">
    <div><h2>What’s behind your numbers?</h2>
      <p>TradePilot Coach helps you review decisions, spot recurring mistakes and improve trading discipline.</p>
    </div>
    <div className="tool-actions">
      {[[destination, "Get Started Free"], ["/how-tradepilot-works", "Explore TradePilot Coach"]].map(([to, label], index) =>
        <Link key={to} className={`marketing-button ${index ? "ghost" : "primary"}`} to={to}
          onClick={() => trackSeoToolCtaClick(path, toolId(tool), label, to.split("?")[0], "public_calculator_cta_clicked")}>
          {label}
        </Link>)}
    </div>
  </aside>;
}

export function RelatedTools({ current }: { current: Tool }) {
  return <nav className="tool-related" aria-label="Related calculators">
    <h2>Related calculators</h2>
    {tools.filter(key => key !== current).map(key =>
      <Link key={key} to={catalog[key].path}>{catalog[key].title} <span aria-hidden="true">→</span></Link>)}
  </nav>;
}
