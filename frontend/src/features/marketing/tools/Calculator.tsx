import { useState, type ReactNode } from "react";
import { drawdown, InputError, positionSize, profitLoss, riskReward } from "./calculations";
import { instruments, type SymbolCode } from "./instruments";
import { useToolEvents } from "./ToolLinks";
import type { Planner } from "./catalog";

const money = new Intl.NumberFormat("en-US", { style: "currency", currency: "USD" });
const decimal = new Intl.NumberFormat("en-US", { maximumFractionDigits: 2 });
const usd = (value: number) => money.format(value);
const num = (value: number) => decimal.format(value);
const pct = (value: number) => value > 0 && value < 0.005 ? "<0.01%" : num(value) + "%";
const ratio = (value: number) => num(value) + ":1";
const categories = [...new Set(Object.values(instruments).map(item => item.category))];

function example(tool: Planner) {
  return {
    symbol: "NQ" as SymbolCode, commission: "0", balance: "", method: "fixed" as "fixed" | "percent",
    fixed: "200", percent: "1", distance: "5", unit: "points" as "points" | "ticks",
    direction: "long" as "long" | "short", contracts: tool === "reward" ? "1" : "2",
    entry: tool === "reward" ? "100" : "20000", exit: "20010", stop: "95", target: "115",
    model: "eod" as "static" | "eod" | "intraday", start: "50000", current: "51200",
    equity: "", maximum: "2000", high: "52000", cap: "", proposed: "300",
  };
}
type Values = ReturnType<typeof example>;
type Summary = { label: string; value: string; rows: [string, string][]; warning?: string; visual?: ReactNode };

function summarize(tool: Planner, v: Values): Summary {
  function read(key: keyof Values) {
    const raw = v[key].trim();
    if (!raw) throw new InputError(key, "Enter a value.");
    if (!/^(?:\d+|\d{1,3}(?:,\d{3})+)?(?:\.\d{0,2})?$/.test(raw) || raw === ".")
      throw new InputError(key, "Use a non-negative number with up to two decimal places.");
    return Number(raw.replace(/,/g, ""));
  }
  const optional = (key: keyof Values) => v[key].trim() ? read(key) : undefined;
  if (tool === "drawdown") {
    const trailing = v.model !== "static";
    const r = drawdown({ model: v.model, start: read("start"), current: read("current"), equity: optional("equity"),
      maximum: read("maximum"), high: trailing ? read("high") : undefined, cap: trailing ? optional("cap") : undefined,
      proposed: read("proposed") });
    return { label: "Remaining drawdown buffer", value: usd(r.buffer),
      rows: [["Estimated threshold", usd(r.threshold)], ["Buffer after proposed loss", usd(r.after)],
        ["Buffer consumed by loss", r.consumed === null ? "No buffer left" : pct(r.consumed)]],
      warning: r.buffer <= 0 ? "The account is at or below the threshold." : r.atLimit
        ? "This loss would reach or exceed the available buffer." : undefined };
  }
  const contract = { symbol: v.symbol, commission: optional("commission") };
  if (tool === "size") {
    const r = positionSize({ ...contract, balance: optional("balance"), method: v.method,
      risk: read(v.method), distance: read("distance"), unit: v.unit });
    return { label: "Maximum whole contracts", value: num(r.contracts),
      rows: [["Risk budget", usd(r.budget)], ["Risk per contract", usd(r.perContract)],
        ["Total estimated risk", usd(r.total)], ["Unused risk budget", usd(r.remaining)],
        ["Stop distance", `${num(r.stopPoints)} points · ${num(r.stopTicks)} ticks`],
        ["Account risk", r.accountRisk === null ? "Add a balance" : pct(r.accountRisk)]],
      warning: !r.contracts ? "The selected stop plus commission exceeds your budget for one contract." : undefined };
  }
  const trade = { ...contract, direction: v.direction, entry: read("entry"), contracts: read("contracts") };
  if (tool === "pnl") {
    const r = profitLoss({ ...trade, exit: read("exit") });
    return { label: "Net P&L", value: usd(r.net), rows: [
      ["Points per contract", num(r.points)], ["Ticks per contract", num(r.ticks)],
      ["Gross P&L", usd(r.gross)], ["Total commissions", usd(r.commissions)]] };
  }
  const target = read("target");
  const stop = read("stop");
  const r = riskReward({ ...trade, stop, target });
  return { label: "Gross reward-to-risk", value: ratio(r.ratio),
    rows: [["Risk", `${num(r.riskPoints)} pts · ${usd(r.risk)}`], ["Potential reward", `${num(r.rewardPoints)} pts · ${usd(r.reward)}`],
      ["Net reward-to-risk", ratio(r.netRatio)], ["Break-even before costs", pct(r.breakEven)],
      ["Break-even after costs", r.netReward < 0 ? "Unreachable" : pct(r.netBreakEven)]],
    warning: r.netReward <= 0 ? "Commissions consume the entire potential gain." : undefined,
    visual: <figure className={`tool-range ${v.direction}`}>
      <figcaption><span>Stop <b>{num(stop)}</b></span><span>Entry <b>{num(trade.entry)}</b></span><span>Target <b>{num(target)}</b></span></figcaption>
      <div aria-hidden="true"><i style={{ width: r.breakEven + "%" }}/></div>
    </figure> };
}

export function Calculator({ tool }: { tool: Planner }) {
  const [values, setValues] = useState(() => example(tool));
  const [edited, setEdited] = useState(false);
  const spec = instruments[values.symbol];
  let result: Summary | undefined;
  let error: InputError | undefined;
  try { result = summarize(tool, values); }
  catch (cause) {
    if (!(cause instanceof InputError)) throw cause;
    error = cause;
  }
  useToolEvents(tool, edited && !!result);

  function update(key: keyof Values, value: string) {
    setEdited(true);
    setValues({ ...values, [key]: value });
  }
  function field(key: keyof Values, label: string, unit = "", optional = false) {
    const invalid = error?.field === key || (error?.field === "risk" && key === values.method);
    return <div className="tool-field">
      <label htmlFor={key}>{label}{unit && ` (${unit})`}{optional && <small>Optional</small>}</label>
      <input id={key} type="text" autoComplete="off" inputMode={key === "contracts" ? "numeric" : "decimal"}
        value={values[key]} onChange={e => update(key, e.target.value)}
        aria-invalid={invalid} aria-describedby={invalid ? "tool-error" : undefined} />
      {invalid && <small id="tool-error" role="alert">{error?.message}</small>}
    </div>;
  }
  function select(key: keyof Values, label: string, options: Record<string, string>) {
    return <div className="tool-field"><label htmlFor={key}>{label}</label>
      <select id={key} value={values[key]} onChange={e => update(key, e.target.value)}>
        {Object.entries(options).map(([value, name]) => <option key={value} value={value}>{name}</option>)}
      </select></div>;
  }
  const trailing = values.model !== "static";
  return <section className="tool-workspace" aria-label="Calculator">
    <div className="tool-inputs">
      <div className="tool-bar"><h2>{tool === "drawdown" ? "Account rules" : "Trade details"}</h2>
        <button type="button" onClick={() => { setValues(example(tool)); setEdited(false); }}>Reset</button>
      </div>
      <div className="tool-fields">
        {tool === "drawdown" ? <>
          {select("model", "Drawdown model", { static: "Static", eod: "End-of-day trailing", intraday: "Intraday trailing" })}
          {field("maximum", "Maximum drawdown", "$")}
          {field("start", "Starting balance", "$")}
          {field("current", "Current balance", "$")}
          {field("equity", "Current equity", "$", true)}
          {field("proposed", "Proposed trade risk", "$")}
          {trailing && field("high", values.model === "eod" ? "Highest closing balance" : "Intraday high-water mark", "$")}
          {trailing && field("cap", "Threshold cap", "$", true)}
        </> : <>
          <div className="tool-field"><label htmlFor="symbol">Futures instrument</label>
            <select id="symbol" value={values.symbol} onChange={e => update("symbol", e.target.value)}>
              {categories.map(category => <optgroup key={category} label={category}>
                {Object.entries(instruments).filter(([, item]) => item.category === category).map(([symbol, item]) =>
                  <option key={symbol} value={symbol}>{symbol} · {item.name}</option>)}
              </optgroup>)}
            </select>
          </div>
          {tool === "size" ? <>
            {field("balance", "Account balance", "$", values.method === "fixed")}
            {select("method", "Risk method", { fixed: "Fixed dollars", percent: "Percentage of account" })}
            {field(values.method, "Risk amount", values.method === "fixed" ? "$" : "%")}
            {field("distance", "Stop-loss distance", values.unit)}
            {select("unit", "Stop-loss unit", { points: "Points", ticks: "Ticks" })}
          </> : <>
            {select("direction", "Trade direction", { long: "Long", short: "Short" })}
            {field("entry", "Entry price")}
            {tool === "pnl" ? field("exit", "Exit price") : <>
              {field("stop", "Stop-loss price")}{field("target", "Target price")}
            </>}
            {field("contracts", "Contracts")}
          </>}
          {field("commission", "Round-trip commission per contract", "$", true)}
        </>}
      </div>
      {tool === "drawdown" ? <p className="tool-note">Balance includes closed trades. Enter equity to include open P&amp;L in the buffer. Use the same basis for the intraday peak. Rules vary by provider and account type. This estimate uses your inputs.</p>
        : <p className="tool-note"><a href={spec.specs}>{values.symbol} specs</a> · {usd(spec.pointValue)} per point · {num(spec.tickSize)} points per tick · {usd(spec.tickValue)} per tick</p>}
    </div>
    <aside className="tool-result" aria-live="polite" aria-atomic="true">
      {result ? <>
        <h2>{result.label}</h2><strong>{result.value}</strong>
        {result.visual}
        <dl>{result.rows.map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{value}</dd></div>)}</dl>
        {result.warning && <p className="tool-warning">{result.warning}</p>}
      </> : <p>Check the highlighted field to see your estimate.</p>}
    </aside>
  </section>;
}
