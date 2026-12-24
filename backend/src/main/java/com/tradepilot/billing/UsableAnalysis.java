package com.tradepilot.billing;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Validate the actual provider payload before DTO coercion or enrichment can hide omissions. */
public final class UsableAnalysis {
    private UsableAnalysis() {}

    /** A rejected answer is terminal for this intent, even on adapters that retry transport errors. */
    public static final class Rejected extends ResponseStatusException {
        private Rejected() {
            super(HttpStatus.BAD_GATEWAY, "No usable analysis was returned. Check your balance before retrying.");
        }
    }

    public static ResponseStatusException failure() {
        return new Rejected();
    }

    /** A response was received. Invalid JSON is a rejected answer, not a transport retry. */
    public static JsonNode readObject(ObjectMapper mapper, String text) {
        if (text == null) throw failure();
        try {
            JsonNode json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(text);
            if (json == null || !json.isObject() || failed(json) || json.hasNonNull("refusal")) throw failure();
            return json;
        } catch (java.io.IOException error) {
            throw failure();
        }
    }

    public static String content(JsonNode root) {
        if (root == null || failed(root)) throw failure();
        var choice = root.path("choices").path(0);
        var message = choice.path("message");
        var refusal = message.path("refusal");
        if (failed(choice) || failed(message) || !"stop".equals(choice.path("finish_reason").asText())
                || !(refusal.isMissingNode() || refusal.isNull() || (refusal.isTextual() && refusal.asText().isBlank()))
                || !message.path("content").isTextual() || message.path("content").textValue().isBlank()) throw failure();
        return message.path("content").textValue();
    }

    public static <T> T parse(ObjectMapper mapper, String text, Class<T> type, String words, String lists, String scores) {
        JsonNode json = readObject(mapper, text);
        try {
            boolean hasAnalysis = false;
            for (String name : words.split(" ")) {
                String key = requireText(json.path(name));
                // A missing individual metric is legitimate. A grade and only unavailable fields are not.
                if (!name.equals("grade") && !UNAVAILABLE.contains(key)) hasAnalysis = true;
            }
            if (!hasAnalysis || internalFallback(json)) throw failure();
            // With no screenshot this field is optional, but a supplied explanation must still be usable.
            if (json.hasNonNull("chartAnalysis") && !words.contains("chartAnalysis")
                    && !"".equals(json.path("chartAnalysis").textValue())) requireText(json.path("chartAnalysis"));
            if (json.has("grade") && !json.path("grade").asText().matches("[ABCDF][+-]?")) throw failure();
            if (!lists.isEmpty()) for (String name : lists.split(" ")) {
                var items = json.path(name);
                if (!items.isArray()) throw failure();
                boolean actionable = false;
                for (var item : items) {
                    if (!UNAVAILABLE.contains(requireText(item))) actionable = true;
                }
                if ("improvementPlan".equals(name) && !actionable) throw failure();
            }
            if (!scores.isEmpty()) for (String name : scores.split(" ")) {
                var score = json.path(name);
                if (!score.isIntegralNumber() || !score.canConvertToInt() || score.intValue() < 0 || score.intValue() > 100) throw failure();
            }
            return mapper.treeToValue(json, type);
        } catch (java.io.IOException error) {
            throw failure();
        }
    }

    private static boolean failed(JsonNode node) {
        return node.hasNonNull("error") || node.hasNonNull("errorMessage") || node.hasNonNull("error_code")
                || node.hasNonNull("errorCode") || node.hasNonNull("incomplete_details")
                || failedStatus(node.path("status")) || failedStatus(node.path("status_code"))
                || failedStatus(node.path("statusCode")) || failedStatus(node.path("httpStatus"))
                || node.path("fallback").asBoolean() || node.path("isFallback").asBoolean()
                || (node.hasNonNull("success") && !node.path("success").asBoolean())
                || (node.hasNonNull("aiGenerated") && !node.path("aiGenerated").asBoolean());
    }

    private static boolean failedStatus(JsonNode status) {
        if (status.isMissingNode() || status.isNull()) return false;
        String key = comparisonKey(status.asText());
        return switch (key) {
            case "failed", "failure", "error", "refused", "incomplete", "cancelled", "canceled",
                    "fallback", "unavailable", "expired", "timeout", "timedout", "rejected", "ratelimited",
                    "queued", "pending", "inprogress" -> true;
            default -> !key.isEmpty() && (key.matches("(?:http)?[45][0-9]{2}.*") || technicalOnly(key));
        };
    }

    private static boolean matches(JsonNode json, String field, String phrase) {
        return comparisonKey(phrase).equals(comparisonKey(json.path(field).asText()));
    }

    // Match paired signatures of local deterministic templates without banning individual trading phrases.
    private static boolean internalFallback(JsonNode json) {
        return (matches(json, "executionPattern", "Review whether each entry waited for confirmation before continuation.")
                    && matches(json, "riskManagementPattern", "Keep contract size consistent until the session proves stable."))
                || (matches(json, "improvementTrend", "Trend is calculated from consistency, discipline, win rate, and emotional stability over time.")
                    && matches(json, "confidenceSummary", "Confidence should be anchored to your best setup and strongest session, not recent P&L."))
                || (matches(json, "encouragement", "The goal is not only greener P&L; it is a cleaner process that can repeat.")
                    && (matches(json, "theme", "Process is holding up") || matches(json, "theme", "Process pressure month")));
    }

    private static final Set<String> UNAVAILABLE = Set.of("na", "none", "unknown", "unavailable",
            "notavailable", "notapplicable", "notenoughdata", "insufficientdata", "nodata", "notprovided");

    // Inspect the label, never a link target, title, reference definition or bare URL.
    // The original value still goes to the DTO. This is not a Markdown or HTML renderer.
    private static final Pattern METADATA = Pattern.compile(
            "(?im)^[>\\h]*(?:\\d+[.)](?:\\h+|$)|(?:```|~~~)\\w*\\h*$|\\[[^\\]\\r\\n]+\\]:\\h*\\S+.*$)"
            + "|</?[a-zA-Z]+(?:\\s+[^<>]*)?/?>|&(?:nbsp|zwj|zwnj|#\\d+|#x[\\da-f]+);"
            + "|(?:https?://|www\\.)[^\\s<>]+");

    private static String labelText(String text) {
        StringBuilder visible = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            visible.append(ch);
            if (ch != ']') continue;
            int start = i + 1;
            while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
            if (start == text.length()) break;
            char open = text.charAt(start);
            if (open != '(' && open != '[') continue;
            if (open == '[') {
                // Adjacent inline links have separate visible labels.
                int end = text.indexOf(']', start + 1);
                if (end < 0 || (end + 1 < text.length() && text.charAt(end + 1) == '(')) continue;
            }
            char close = open == '(' ? ')' : ']';
            int depth = 1;
            // Consume nested parentheses in a destination without recursive matching.
            for (i = start; i + 1 < text.length() && depth > 0;) {
                char c = text.charAt(++i);
                if (c == '\\' && i + 1 < text.length()) i++;
                else if (c == open) depth++;
                else if (c == close) depth--;
            }
        }
        return visible.toString();
    }

    private static String comparisonKey(String original) {
        String text = Normalizer.normalize(original, Normalizer.Form.NFKC);
        StringBuilder clean = new StringBuilder();
        text.codePoints().filter(c -> Character.getType(c) != Character.FORMAT)
                .filter(c -> c != 0x115F && c != 0x1160 && c != 0x3164 && c != 0xFFA0)
                .forEach(clean::appendCodePoint);
        StringBuilder key = new StringBuilder();
        String label = REFERENCE.matcher(labelText(clean.toString())).replaceFirst("");
        METADATA.matcher(label).replaceAll("").codePoints()
                .filter(Character::isLetterOrDigit).forEach(key::appendCodePoint);
        return key.toString().toLowerCase(Locale.ROOT);
    }

    // Recognize complete technical messages, including sequences of status, cause and recovery
    // instructions. A partial match (e.g. "retry ... after the breakout") is never sufficient.
    private static final String SOURCE = "(?:openai|ai|provider|api|server|system|network|technical|upstream)";
    private static final String REPORT = "(?:ai)?(?:chart|trade|session|daily|weekly|performance|pre)?"
            + "(?:analysis|review|coaching|coach|timeline|generation|response|report|request|result|service|tradingdna|leakdetector|tradingplaybook)";
    private static final String CODE = "[45][0-9]{2}(?![0-9])";
    // Only numeric quantities take single-letter units. Otherwise "a short delay"
    // could be consumed as "a s" followed by an unrecognized suffix.
    private static final String TIME_UNIT = "(?:moments?|seconds?|minutes?|hours?|secs?|mins?|hrs?)";
    private static final String DURATION = "(?:[0-9]++(?:" + TIME_UNIT + "|ms|s|m)"
            + "|(?:a(?:few|coupleof)?|one|two|several)" + TIME_UNIT + ")(?:ortwo)?";
    // Normalization removes spaces and punctuation. Keep "and" with the next
    // duration only, leaving "and retry" for the retry rule. Allow up to three parts.
    private static final String COMPOUND_DURATION = DURATION + "(?:(?:and)?" + DURATION + "){0,2}";
    private static final String DELAY = "(?:in|after|for)?(?:ashort(?:delay|wait|while|time)|sometime|alittle(?:while|bit)?"
            + "|abit|awhile|briefly|untillater|" + COMPOUND_DURATION + ")";
    private static final Pattern STATUS = Pattern.compile(
            "(?:" + SOURCE + ")?(?:api)?(?:http(?:10|11|2|3)?(?:status)?(?:error)?|(?:status|error))(?:code)?" + CODE
            + "|" + CODE + "(?=[a-z])"
            + "|badrequest|unauthori[sz]ed|forbidden|notfound|requesttimeout|toomanyrequests"
            + "|internalservererror|badgateway|gatewaytimeout|methodnotallowed|unprocessableentity"
            + "|with(?:http)?(?:status|error)?(?:code)?" + CODE);
    private static final Pattern STATE = Pattern.compile(
            "(?:(?:the|your|this|saved|unexpected|unknown|internal|temporary|synthetic)?(?:" + SOURCE + ")?(?:api)?(?:" + REPORT + ")?"
            + "(?:service|provider|generation|authentication|server|api|request|connection)?"
            + "(?:is|was|hasbeen|has)?(?:currently|temporarily)?"
            + "(?:unavailable|notavailable(?:yet)?|failed|failure|timedout|timeout|refused|error|overloaded|interrupted|cancelled|canceled|ratelimited))"
            + "|(?:the|your)?(?:ai|api|provider|request)?ratelimit(?:hasbeen|was|is)?(?:exceeded|reached|error|failure|failed)?"
            + "|you(?:have|ve)?(?:exceeded|reached)(?:your|the)?(?:api)?ratelimit|insufficientquota"
            + "|(?:the|your)?(?:api)?requestlimit(?:exceeded|reached)|you(?:are|re)(?:being)?ratelimited"
            + "|(?:the)?(?:ai)?(?:service|provider|server|system)(?:is)?(?:temporarily|currently)?(?:busy|down|experiencingissues)"
            + "|(?:the|your)?request(?:was|hasbeen)?(?:rejected|throttled)|temporaryconnectionissue");
    private static final Pattern FAILURE = Pattern.compile(
            "(?:i|we)?(?:am|are|was|were|re|m)?(?:currently|temporarily)?(?:unableto|failedto|couldnot|couldnt|cannot|cant)"
            + "(?:generate|provide|complete|process|load|start|open|fulfill|handle)(?:this|the|your|an|a)?" + REPORT + "(?:preview)?"
            + "|(?:the|your|saved)?" + REPORT + "(?:couldnot|couldnt|cannot|wasnot)(?:be)?(?:generated|completed|processed|loaded|delivered|returned|read)"
            + "|no(?:new|usable|ai)?(?:analysis|review|summary|headline|response|result)"
            + "(?:was|is)?(?:delivered|confirmed|returned|available|generated|received)?"
            + "|no(?:strengths|mistakes|improvementplan)(?:returned|listed)"
            + "|(?:(?:therewas|weencountered)?(?:an?)?(?:unexpected|unknown|internal|technical|temporary)?error(?:(?:has)?occurred)?"
            + "|somethingwentwrong)(?:while)?(?:generating|processing|loading|completing|providing)(?:your|this|the|an|a)?" + REPORT
            + "|(?:an?)?(?:unexpected|unknown|internal|technical|temporary)?error(?:has)?occurred"
            + "|(?:the)?(?:ai)?(?:" + SOURCE + ")(?:api|service)?(?:returned|encountered)(?:an?)?(?:(?=error|http|unexpectederror|internalerror|temporaryerror)|" + CODE + ")"
            + "|somethingwentwrong|temporaryservicefailure|emptyresponse(?:received)?|invalid(?:ai)?response"
            + "|" + REPORT + "returnednousable(?:headline|summary|response|analysis)|paidreviewis(?:temporarily)?unavailable|yoursavedplaybookisunchanged"
            + "|connectionreset|validationfailed|(?:we(?:are|re)(?:currently)?experiencing)?technicaldifficulties"
            + "|thelatestattemptfailed|(?:review)?statusunknown|(?:i|we)?(?:am|are|re|m)?sorry(?:but)?|oops");

    // A retry is a technical instruction even without a delay. A bare "Wait." or
    // "Wait 20 minutes." is trading advice unless a failure or a retry supplies context.
    private static final String POLITE = "(?:please|kindly|youcan)";
    private static final String WAIT = "wait(?:" + DELAY + ")?";
    private static final String REQUEST = "(?:your|the|this)?request";
    private static final String AGAIN = "(?:try(?:" + REQUEST + ")?again|submit" + REQUEST + "again|retry|resubmit|tryoncemore)";
    private static final String PREPARATION = "(?:refresh|slowdown|" + WAIT + ")(?:andthen|and|then)?(?:please|kindly)?";
    private static final Pattern RETRY = Pattern.compile(
            "retrying[0-9]++|" + POLITE + "?(?:" + PREPARATION + ")?" + AGAIN
            + "(?:(?:the|your|this)?(?:request|analysis|review|generation))?(?:again)?"
            + "(?:later|soon|shortly|now|" + DELAY + "|after[0-9]++)?"
            + "(?:[0-9]++credits?|attempt[0-9]++|orcontactsupport)?"
            + "|" + POLITE + "?" + WAIT + "before(?:tryingagain|retrying|resubmitting|submitting" + REQUEST + "again|you" + AGAIN + ")"
            + "|rightnow|atthistime|seefordetails");
    private static final Pattern WAIT_INSTRUCTION = Pattern.compile(POLITE + WAIT);
    private static final Pattern WAIT_AFTER_FAILURE = Pattern.compile(WAIT);

    private static final Pattern NOTICE = Pattern.compile(
            "(?:check|reopen)(?:your|the|this)?(?:saved(?:review|report|analysis)|trade|existingreviewstatus|updated)?"
            + "(?:andcheck|and)?(?:your)?(?:credits?|creditbalance|balance)?beforeretrying"
            + "|(?:eligible|your)credits(?:were|havebeen)(?:returned|restored)|theoriginalrecurringallowancehasexpired"
            + "|showingyourearlierreport|anysavedcommentaryisfromanearlierreport"
            + "|creditsunavailable|(?:refresh|reopenthistrade)beforegenerating"
            + "|(?:aianalysis|review)idwasnotreturnedfrombackend|generationisalreadyinprogress"
            + "|tradingdnacouldnotaccessthataccount|selectoneofyourcurrentaccountsandtryagain"
            + "|(?:user|trade|tradingaccount|resource|playbooksetup|" + REPORT + ")notfound|executionscoreisunavailableforthistrade"
            + "|(?:cached)?(?:ai)?(?:review|analysis)(?:generationstarted|returned)|cachedreview"
            + "|(?:daily|weekly)coachisbeinggenerated|aicoachisanalyzingyourtrades|thispagewillupdateautomatically"
            + "|aicompletiondidnotpersistausableresult|aijobcreationmustownitstransaction"
            + "|savedanalysiscurrentinputsmaydiffer|(?:savedchapterscannotbereplaced|regenerationwouldreplaceasavedchapter)"
            + "|asaved(?:chapteralreadyexists|reviewexistsforthissession|reportchanged)|reopenitwithoutspendingcredits"
            + "|invalid(?:savedreport|generationrequest)|reviewitbeforegeneratinganother|alreadyreceived"
            + "|checkthesavedreportandbalancebeforestartinganotherrequest|requestidentitybelongstoadifferentaction"
            + "|startanewrequestusingthepricedgenerationbutton|no(?:ai)?credits(?:were)?used(?:forthisresult)?");

    // Application quota notices and unpriced empty-state templates are not provider analysis.
    private static final Pattern LIMIT = Pattern.compile(
            "(?:(?:dailycoach|weeklycoach|tradingdna)(?:generation)?)?limitreached"
            + "|youhavereached(?:thismonths" + REPORT + "(?:generation)?limit|youraitradingplaybookgenerationlimit|yourfreeplanlimitfor" + REPORT + "(?:s|generations)?)"
            + "|youhaveusedallaicreditsforthismonth|subscriptionrequired|requirespro"
            + "|showingcached(?:daily|weekly)coachsnapshot|cachedanalysisremainsviewable(?:whenavailable)?|cachedreviewsremainavailable"
            + "|nocached(?:(?:coach)?snapshot|analysis)isavailablefor(?:this(?:date|week)|(?:the|your)currenttradedata)"
            + "|tryanother(?:date|week)withanexistingsnapshotorwaituntilyourlimitresets"
            + "|aicreditlimitreached|buycreditsorwaituntilyourplanresets"
            + "|upgradetopro(?:tounlock|toaccess)" + REPORT
            + "|(?:need|requires)[0-9]++credits?[0-9]++available|nocredits(?:available|consumed)"
            + "|thisanalysisrequires[0-9]++creditsyouhave[0-9]++|youhave[0-9]++aicreditsremaining"
            + "|aireviewrequires[0-9]++reviewedtrades|linkandreviewatleast[0-9]++tradesbeforegeneratinganaiperformancereview"
            + "|currentprogress[0-9]++of[0-9]++reviewedtradesnocreditsareconsumeduntilthisactioniseligible");

    private static final Pattern EMPTY_STATE = Pattern.compile(
            "notradingactivitythismonth|limiteddataatleastfivetradesareneededforafullchapter"
            + "|noai(?:coachsnapshots|review)yet|tradehasinsufficientdataforaireview"
            + "|notrades(?:toreview|(?:found)?forthis(?:date|week)|foundforthistradingdnaperiod|foundintheselecteddaterange)?"
            + "|importtrades(?:before(?:generatinganalysis|regenerating(?:weekly)?coachfeedback)|forthissessiontogenerateaireview)"
            + "|notenoughtrade(?:syet|historyyetforreliabletradingdna)"
            + "|importmoretrades(?:tounlockameaningfultradingdnaanalysis|thengeneratetradingdnatoidentifyrecurringbehavior)"
            + "|currentsample(?:size)?[0-9]++trades|importatleast[0-9]++tradestogenerateareliablelongtermtrend");

    // Closed, parameterized application templates. Only the allowed parameter positions vary.
    private static final Pattern APPLICATION_ERROR = Pattern.compile(
            "(?:account|trade)idisrequired(?:foraitradereview)?|coachsnapshotnotfound[0-9]++"
            + "|invalidvalueforparameter(?:accountid|tradeid|date|startdate|enddate|weekstart|timeframedays|includeallaccounts"
            + "|type|reviewid|analysisid|setupid|assignmentid|id|market|timeframe|page|size|days|forcerefresh"
            + "|status|file|search|tradernote|journaltext)"
            + "(?:expectedformatyyyymmdd)?|requestbodyis(?:invalid|toolarge)"
            + "|(?:authenticateduseris|authentication)required|accessdenied|invalidorexpiredtoken"
            + "|cannot(?:validate|verify)theexistingcoachsummary|weeklycoachpreviewisnotavailable"
            + "|(?:failedto|unableto)(?:hash|serialize|read|persist|generate)"
            + "(?:coach(?:reviewhash|object)|leakdetector(?:data|result|cache)|performancetimeline(?:data|snapshot)"
            + "|playbook(?:analysis|data|rules)|aireflection|aitradeanalysisrequest|tradingdna(?:context|data)|aipreanalysisresponse)");

    // apiError.ts can append a single request ID. Match it before collapsing spaces,
    // so an ID cannot swallow a trailing sentence of genuine coaching.
    private static final Pattern REFERENCE = Pattern.compile(
            "(?iu)\\breference\\s++id\\s*+:\\s*+[\\p{L}\\p{Nd}._-]{1,80}+[*~`]*+\\s*+$");

    // Fixed parts of product notices are easier to audit in their displayed form.
    // Each can accompany another notice. Only a full sequence disqualifies an answer.
    private static Pattern notices(String... messages) {
        return Pattern.compile(Arrays.stream(messages).map(UsableAnalysis::comparisonKey)
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(Pattern::quote).collect(Collectors.joining("|")));
    }

    private static final Pattern DELIVERY = notices(
            "AI executor has shut down", "No pending AI job belongs to this owner", "Nested generation",
            "Unexpected credit owner", "Missing draft owner", "OPENAI_API_KEY is missing",
            "This request belongs to another action or draft", "Open a saved trade and use its priced chart analysis action",
            "Selected account is no longer available", "Unexpected account", "Start date cannot be after end date",
            "Incomplete trade", "Please sign in again", "Request conflicts with existing data",
            "Legacy weekly AI reflection is unavailable", "Use Weekly Coach for production AI coaching",
            "Checking plan and credits", "Use Retry above if unavailable", "Cached leak results remain viewable",
            "Recovered the original draft", "No new charge", "Draft not confirmed",
            "Retry the same description and account to recover an interrupted draft",
            "Saved analysis. Your trading inputs may have changed", "Saved analysis. Current trades may differ",
            "Saved report. The current data or analysis window may differ",
            "Saved commentary from an earlier review. Current setup metrics may differ",
            "Existing AI trade analysis found", "Existing AI review found",
            "Showing previous analysis while TradePilot generates a refreshed version",
            "Select one of your current trading accounts, or All Accounts, to load Trading DNA");
    private static final Pattern NO_SAMPLE = notices(
            "No trades were found for this session",
            "Select a trading day with executions to review the film",
            "No trades on this date",
            "Select a trading day with imported trades to review the session film",
            "Import trades for this week to generate AI coaching",
            "Import trades for this account, then generate a Daily Coach snapshot to review behavior, mistakes, and next-session focus",
            "Import trades for this account, then generate a Weekly Coach snapshot to review recurring patterns, best setups, and next-week focus",
            "More trades needed",
            "Import trades for this account to generate AI Leak Detector",
            "Import more trades to detect statistically meaningful leaks",
            "Your journey needs more trade history",
            "Import more trades to build your performance journey",
            "Full chapters require at least five valid trades",
            "Limited months never consume AI credits",
            "This commentary reflects the saved review",
            "Current metrics may differ",
            "No setup/direction review available because there were no trades on this date",
            "No setup review available because there were no trades this week",
            "No emotional trading data available due to lack of trades",
            "No emotional or behavioral pattern can be assessed because there were no trades this week",
            "No emotional or behavioral pattern can be assessed without trades",
            "No cached account-level leak result yet", "No timeline data available yet", "No weekly trade data yet",
            "No trades found for AI Leak Detector", "Import trades before generating leak analysis",
            "Import trades for this week before generating weekly coaching",
            "Import trades first to generate a meaningful daily coach", "Import trades for this date before drawing conclusions",
            "Import trades first, then review the next session plan", "Import trades for this week, then generate weekly coach feedback",
            "No trades were recorded for this month, so TradePilot cannot judge progress",
            "No confidence because there was no trading activity",
            "At least one month needs five trades before regeneration uses AI credits",
            "This month needs more data before a full chapter can be scored",
            "Import trades or journal the next active month before drawing conclusions",
            "This month has fewer than five trades, so the timeline shows metrics without a full chapter",
            "Collect at least five valid trades before using this month as a coaching chapter");
    private static final Pattern CHART_FALLBACK = notices(
            "AI response could not be safely interpreted, so TradePilot returned a no-trade fallback",
            "AI provider is not configured, so TradePilot cannot read the chart screenshot",
            "No trade. TradePilot could not produce a safe chart interpretation", "Upload a clearer chart or try again",
            "No structural invalidation can be assessed without chart analysis", "Do not treat this as a market read",
            "Bullish path cannot be assessed without a safe chart interpretation",
            "Bearish path cannot be assessed without a safe chart interpretation", "Try again with a readable chart screenshot",
            "TradePilot could not safely interpret the screenshot",
            "No chart interpretation is available, so TradePilot cannot produce a setup plan",
            "Upload a readable ES/NQ chart screenshot and try again", "Do not treat this fallback as market analysis",
            "AI response did not match the pre-analysis schema", "AI response omitted required setup conditions",
            "Unable to read uploaded screenshot", "AI Pre-Analysis could not validate the chart response",
            "Chart screenshot is required", "Stored AI Pre-Analysis response is invalid");

    private static final Set<String> PLACEHOLDERS = Set.of("null", "undefined", "string", "placeholder");

    private static boolean technicalOnly(String key) {
        if (UNAVAILABLE.contains(key)) return false; // permitted per metric, never sufficient for the full report
        if (PLACEHOLDERS.contains(key)) return true;
        Matcher[] fragments = {
                STATUS.matcher(key), FAILURE.matcher(key), STATE.matcher(key), RETRY.matcher(key),
                NOTICE.matcher(key), LIMIT.matcher(key), EMPTY_STATE.matcher(key), APPLICATION_ERROR.matcher(key),
                DELIVERY.matcher(key), NO_SAMPLE.matcher(key), CHART_FALLBACK.matcher(key),
                WAIT_INSTRUCTION.matcher(key)};
        Matcher waitAfterFailure = WAIT_AFTER_FAILURE.matcher(key);
        // Consume the longest complete fragment. For example "failed to generate" must take
        // precedence over "failed". A bare number is only a suffix after a recognized failure.
        for (int at = 0; at < key.length();) {
            int next = at;
            for (var fragment : fragments) {
                if (fragment.region(at, key.length()).lookingAt()) next = Math.max(next, fragment.end());
            }
            if (at > 0 && waitAfterFailure.region(at, key.length()).lookingAt()) {
                next = Math.max(next, waitAfterFailure.end());
            }
            if (next == at) return at > 0 && key.length() - at == 3 && key.substring(at).matches(CODE);
            at = next;
        }
        return true;
    }

    private static String requireText(JsonNode value) {
        if (!value.isTextual()) throw failure();
        String key = comparisonKey(value.textValue());
        if (key.isEmpty() || technicalOnly(key)) throw failure();
        return key;
    }
}
