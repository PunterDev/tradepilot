import { Link, useLocation } from "react-router-dom";
import Seo from "../../../components/Seo";
import { pageStructuredData } from "../../../seo/structuredData";
import { MarketingShell } from "../MarketingLayout";
import { Breadcrumbs } from "../Breadcrumbs";
import "../HomePage.css";
import { catalog, tools } from "./catalog";
import { RelatedTools, ToolCta } from "./ToolLinks";
import { Calculator } from "./Calculator";

const directory = {
  title: "Free Futures Trading Calculators", path: "/tools",
  description: "Plan your trades, manage your risk, and make more informed trading decisions.",
};

export default function ToolsPage() {
  const { pathname } = useLocation();
  const key = tools.find(id => catalog[id].path === pathname.toLowerCase().replace(/\/$/, ""));
  const tool = key && key !== "expectancy" ? catalog[key] : null;
  const { path, title: heading, description } = tool ?? directory;
  const title = heading + " | TradePilot Coach";
  const breadcrumbs = [{ label: "Home", path: "/" }, { label: "Free Tools", path: "/tools" }];
  if (tool) breadcrumbs.push({ label: heading, path });
  return <MarketingShell>
    <Seo title={title} path={path} description={description}
      structuredData={pageStructuredData({ path, title, description, breadcrumbs })} />
    <div className="marketing-container tool-page">
      <Breadcrumbs items={breadcrumbs} />
      <header className="tool-header">
        <h1>{heading}</h1>
        <p>{description}</p>
      </header>
      {tool && key && key !== "expectancy" ? <>
        <Calculator key={key} tool={key} />
        <ToolCta tool={key} />
        <div className="tool-guide">
          <article><h2>How it’s calculated</h2><p>{tool.formula}</p>
            <h3>Example</h3><p>{tool.example}</p>
          </article>
          <article><h2>Frequently asked questions</h2>
            {tool.faq.map(([question, answer]) => <div key={question}><h3>{question}</h3><p>{answer}</p></div>)}
          </article>
        </div>
        <RelatedTools current={key} />
      </> : <>
        <div className="tool-cards">
          {tools.map(id => {
            const item = catalog[id];
            return <Link className="tool-card" key={id} to={item.path}>
              <svg width="30" height="30" viewBox="0 0 24 24" stroke="currentColor" fill="none" strokeWidth="1.7" strokeLinejoin="round" strokeLinecap="round" aria-hidden="true"><path d={item.icon}/></svg>
              <h2>{item.title}</h2><p>{item.description}</p>
              <span>Open calculator <span aria-hidden="true">→</span></span>
            </Link>;
          })}
        </div>
        <p className="tool-note">No signup required. Calculations run in your browser.</p>
      </>}
    </div>
  </MarketingShell>;
}
