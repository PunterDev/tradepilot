import { proBilling } from "./billingFixture";
import type { Page } from "@playwright/test";

export const tradingDay = "2026-10-12";
const user = { id: 33, name: "Morgan Lee", email: "mobile@example.test", plan: "PRO", role: "USER" };
const account = { id: 7, name: "Morning Futures", propFirm: "TOPSTEP", accountType: "FUNDED", status: "ACTIVE", startingBalance: 50000 };
const second = { ...account, id: 8, name: "Practice · New York opening range and afternoon review" };
const revision = "a".repeat(64);
const row = { id: 31, accountId: 7, accountName: account.name, symbol: "NQ", market: "FUTURES",
  tradeDate: tradingDay, entryTime: tradingDay+"T09:45:00", exitTime: tradingDay+"T09:50:00",
  side: "LONG", quantity: 1, entryPrice: 20000, exitPrice: 19990, stopPrice: 19990, targetPrice: 20020,
  pnlAmount: -200, pnlR: -1, riskAmount: 200, setup: "Breakout", session: "Morning", outcome: "LOSS" };
const summary = { totalTrades: 4, totalPnl: 100.25, wins: 1, losses: 1, breakevens: 1, unpricedTrades: 1,
  winRate: 33.33, averageR: 0.25, averageWinner: 300.25, averageLoser: -200, profitFactor: 1.5, expectancy: 33.42 };
const days = [-200, 300.25, 0, null].map((netPnl,i) => ({
  date: "2026-10-"+String(12-i).padStart(2,"0"), tradeCount: 1, netPnl, totalR: [-1,1.5,0,null][i],
  winningTrades: +(i===1), losingTrades: +(i===0), breakevenTrades: +(i===2), unpricedTrades: +(i===3), measuredRiskTrades: +(i!==3),
}));
const preview = { detectedFormat: "TRADOVATE", sourceAccountNames: [], totalRows: 1, filledRows: 1, completedTrades: 1,
  cancelledRowsIgnored: 0, invalidRows: 0, incompletePositions: 0, duplicateTrades: 0, warnings: [],
  trades: [{...row, originalBrokerSymbol: "NQ", contractSymbol: "NQ", externalTradeKey: "fixture", sourceExecutionIds: [], duplicate: false }] };

export async function mobileFixture(page: Page, options: { fresh?: boolean; login?: boolean; empty?: boolean; large?: boolean; history?: boolean; setup?: string } = {}) {
  const accounts = options.empty ? [] : [account, second];
  const state = { generations: 0, journalWrites: 0, imports: 0, created: 0, requests: [] as string[] };
  let journal: { accountId: number; journalDate: string } | null = null;
  let reconciliation = "NOT_REVIEWED";
  if (!options.login) await page.addInitScript(({ user, fresh }) => {
    if (!fresh) localStorage.setItem("tradepilot_selected_account_id","7");
    for (const storage of [sessionStorage, localStorage]) {
      storage.setItem("tradepilot_token", "mobile-fixture");
      storage.setItem("tradepilot_user", JSON.stringify(user));
    }
  }, { user, fresh: options.fresh });
  await page.route(/^https?:\/\/[^/]+\/api\//, async route => {
    const req=route.request(), url=new URL(req.url()), path=url.pathname.replace(/^\/api(?:\/v1)?/,"").replace(/\/$/,"");
    const id=Number(url.searchParams.get("accountId") || 7);
    const onSecond=id===8, date=url.searchParams.get("date") || url.searchParams.get("weekStart") || tradingDay;
    const trade={...row,...(options.fresh ? { notes: "Opening plan", followedPlan: true } : {}),setup:options.setup ?? row.setup,accountId:id,accountName:onSecond ? second.name : account.name};
    const send=(json:unknown)=>route.fulfill({json});
    if (req.method()==="OPTIONS") return route.fulfill({status:204});
    state.requests.push(req.method()+" "+path);
    if (path==="/auth/me") return send(user);
    if (path==="/auth/login") return send({...user,userId:user.id,token:"mobile-fixture"});
    if (path==="/accounts") {
      if (req.method()==="POST") {
        const created={...account,...req.postDataJSON(),id:7};
        state.created++; accounts.push(created); return send(created);
      }
      return send(accounts);
    }
    if (path==="/features") return send({v2FeaturesEnabled:false,v3FeaturesEnabled:false,features:{coach:true}});
    if (path==="/billing/subscription") return send(proBilling(user.id).subscription);
    if (path==="/billing/usage") return send({...proBilling(user.id).usage,
      monthlyAiCreditsUsed:6,monthlyAiCreditsRemaining:94,purchasedAiCreditsBalance:0,totalAiCreditsAvailable:94,
      featureCosts:{ AI_TRADE_REVIEW:1, DAILY_COACH:2, WEEKLY_COACH:4, SESSION_REVIEW:2, AI_LEAK_DETECTOR:3 },
      limits:{AI_CREDITS:100},remaining:{AI_CREDITS:94},usageThisMonth:{AI_CREDITS:6}});
    if (path==="/activation/status") return send({ firstInsightAvailable: !options.empty, tradeCount: options.empty ? 0 : 4, totalAiCreditsAvailable:94, hasTradingAccount:accounts.length>0 });
    if (path==="/trades/import/preview") return send(preview);
    if (path==="/trades/import/csv") {state.imports++;return send({preview,savedTrades:[trade],savedCount:1,importId:12});}
    if (path.includes("/reconciliation")) {
      if (req.method()==="PUT") reconciliation=req.postDataJSON().status;
      return send({importId:12,source:"TRADOVATE",tradeCount:1,netPnl:-200,status:reconciliation,mismatchReasons:[]});
    }
    const history = options.history ? 125 : 1;
    const trades = Array.from({length:history},(_,i)=>({...trade,id:31+i}));
    const month = options.large ? [{...days[0],netPnl:-12345678.91}] : options.history ? [{...days[0], tradeCount:history, losingTrades:history, netPnl:-200*history, totalR:-history, measuredRiskTrades:history}] : days;
    if (path==="/trades") return send({content:options.empty?[]:trades.slice(0,100),totalElements:options.empty?0:history});
    if (path==="/analytics/calendar-summary") return send(options.empty?[]:month);
    if (path==="/trades/calendar-day") {
      const index=Number(url.searchParams.get("page")||0);
      return send({accountId:url.searchParams.has("accountId")?id:null,date,month,quantity:history,revision,
        trades:{content:trades.slice(index*100,index*100+100).map(t=>({...t,tradeDate:date})),page:index,size:100,totalElements:history,totalPages:Math.ceil(history/100)}});
    }
    if (path==="/journals/day") {
      if (req.method()==="POST") {state.journalWrites++;journal={...req.postDataJSON().journal,id:21,updatedAt:tradingDay+"T21:00:00Z"};}
      return send({accountId:journal?.accountId ?? (url.searchParams.has("accountId")?id:null), date:journal?.journalDate??date,entry:journal,revision:journal?"b".repeat(64):revision});
    }
    if (path==="/stats/summary") return send(options.empty?{totalTrades:0,wins:0,losses:0,breakevens:0,totalPnl:null,winRate:null}:
      {...summary,totalPnl:options.large?-12345678.91:onSecond?-200:summary.totalPnl});
    if (path.startsWith("/stats/")) return send([{...summary,label:"NQ"}]);
    if (path==="/analytics/friday-opex") {
      const metric={tradeCount:0,totalPnl:null,winRate:null,avgPnl:null,avgWin:null,avgLoss:null};
      return send({allFridays:metric,opexFridays:metric,nonOpexFridays:metric,insight:"Insufficient samples"});
    }
    if (path.startsWith("/analytics/")) return send([]);
    if (/^\/accounts\/\d+\/survival/.test(path)) {
      const accountId=Number(path.split("/")[2]);
      if (path.endsWith("/access")) return send({rolloutMode:"GENERAL_AVAILABILITY",rolloutAvailable:true,premiumAccess:true,readOnly:false});
      if (path.endsWith("/profile")) return send({accountId,currentBalance:"50000",failureThreshold:"48000",plannedRiskPerTrade:"150",dailyLossLimit:"500",personalMaxContracts:2,firmMaxContracts:5,primaryWindowStart:"09:30",primaryWindowEnd:"12:00",timezone:"America/New_York",accountStage:"FUNDED"});
      if (path.endsWith("/commitment")) return send({id:41,accountId,effectiveSessionDate:date,maxAttempts:3,maxSessionLoss:"500",postLossPauseMinutes:20,maxNormalizedExposure:"20"});
      if (path.endsWith("/evaluation")) return send({available:false,rules:[],overallStatus:"ACCEPTED"});
      return send({accountId,sessionDate:date,state:"FRAGILE",currentBalance:"50000.00",failureThreshold:"48000.00",remainingBuffer:"2000.00",plannedRiskPerTrade:"150",typicalLoss:"200",typicalLossSampleSize:6,
        primaryThreat:"Loss size",evidenceStrength:"STRONG",missingDataReasons:[],turningPoint:{detected:false,observableFacts:[],limitations:[]}});
    }
    if (path==="/sessions/review") return send({accountId:id,date,sessionDate:date,account, trades:[trade], timelineTrades:[],totalTrades:1,winners:0,losers:1,totalPnl:-200,netPnl:-200,sessionGrade:"C", sessionDisciplineScore:80,sessionStory:"Review your morning trade."});
    if (req.method()==="POST" && path.startsWith("/ai/")) state.generations++;
    const review={id:66,tradeId:31,status:"COMPLETED",savedAt:tradingDay+"T15:00:00Z",grade:"B",
      summary:state.generations?"Updated review. The stop matched the plan.":"Saved review. The original plan limited the loss.",
      strengths:["You followed the planned exit."],mistakes:[],improvementPlan:["Record the reason for the entry before the next session."]};
    if (path.startsWith("/ai/trade-review/")) return send({id:66,reviewId:66,status:"COMPLETED",review});
    if (path.endsWith("/detail")) return send({trade,journalRevision:revision,aiReview:review,aiReviewCached:true,relatedBehavioralInsights:[],disciplineViolations:[]});
    if (path.includes("/backtests/") || path.endsWith("/access")) return send({allowed:false});
    if (path==="/coach/daily" || path==="/coach/weekly") return send({
      id:42,accountId:id,periodStart:date,periodEnd:date,snapshotType:path.endsWith("daily")?"DAILY":"WEEKLY",
      status:"COMPLETED",totalTrades:4,netPnl:100.25,winRate:33.33,profitFactor:1.5,bestSetup:"Breakout",
      bestSession:"Morning",biggestMistake:"Late entry",selectedDaySummary:"Review your timing before the next session.",
      aiResponseJson:JSON.stringify({summary:"Your exit followed the plan. Keep logging entry reasons for the opening range."})
    });
    if (path==="/coach/snapshots") return send([]);
    if (path.includes("coach") || path.includes("leak")) return route.fulfill({status:204});
    return send({});
  });
  return state;
}
