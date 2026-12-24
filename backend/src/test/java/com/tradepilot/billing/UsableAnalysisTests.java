package com.tradepilot.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class UsableAnalysisTests {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void requireCompletedUnrefusedMessage() throws Exception {
        String json = """
                {"choices":[{"message":{"content":"ready","refusal":null},"finish_reason":"stop"}]}
                """;
        assertEquals("ready", UsableAnalysis.content(mapper.readTree(json)));
        for (String bad : new String[]{json.replace("stop", "length"), json.replace("null", "true"), "{}"}) {
            assertThrows(ResponseStatusException.class, () -> UsableAnalysis.content(mapper.readTree(bad)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"summary", "grade", "improvementPlan", "riskScore"})
    void cannotHideMissingFieldsWithDefaults(String field) throws Exception {
        String json = """
                {"summary":"Hold the stop","grade":"B","improvementPlan":["Journal risk"],"riskScore":90}
                """;
        assertEquals(90, parse(json).get("riskScore").asInt());
        var node = mapper.readTree(json);
        ((com.fasterxml.jackson.databind.node.ObjectNode) node).remove(field);
        assertThrows(ResponseStatusException.class, () -> parse(node.toString()));
        for (String bad : new String[]{json + "{}", json.replace("90", "101"), json.replace("90", "90.5"),
                json.replace("90", "null"), json.replace("90", "80,\"riskScore\":90"),
                json.replace("Hold the stop", "  "), json.replace("\"Journal risk\"", "")}) {
            assertThrows(ResponseStatusException.class, () -> parse(bad));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \t\r\n", "\u00a0", "\u2003", "\u200b", "\u200c", "\u200d", "\ufeff",
            "\u2060", "\u202a\u202e\u2069", "\u0001\u007f", "\u0301\u093f", "\u3164",
            "\u00a0\u200b\u200d\ufeff\u2060\u0305", "### ", "** **", "1. ", "```json\n```", "<br/>",
            "Analysis unavailable. Please try again later.", "### ANALYSIS\u200b UNAVAILABLE!",
            "**Unable to generate analysis.**", "Failed to generate review", "Temporary service failure",
            "Provider unavailable", "request  timed out", "Internal server ERROR!", "Please\ttry again later.",
            "Empty response received", "Invalid AI response", "Provider authentication failure", "Rate-limit failure",
            "Analysis unavailable. Please try again in a few minutes.", "**Error 503: Service unavailable.**",
            "Rate limit exceeded. Please retry in 30 seconds.", "We couldn't generate your analysis. Please try again.",
            "No new result confirmed. Check your saved review and balance before retrying.",
            "No analysis delivered. Check your credit balance before retrying.",
            "[\u200b](https://example.invalid)", "OpenAI API error: 429 Too Many Requests",
            "Provider error: 503", "503 — SERVICE temporarily unavailable", "HTTP 404 Not found",
            "Error 400: bad request", "Error 401: Unauthorized", "Error 403: Forbidden", "HTTP 408 Request Timeout",
            "Error 500: Internal server error", "Error 502: Bad gateway", "HTTP/1.1 504 Gateway Timeout",
            "Something went wrong. Please try again later.", "API request failed", "Analysis could not be completed",
            "Unable to process this request", "The analysis service is unavailable", "Retry your request",
            "AI Coach returned no usable headline", "Error generating a response. Please try again later.",
            "Daily Coach limit reached. No cached coach snapshot is available for this date.",
            "A saved chapter already exists. No credits used.", "Saved review cannot be read",
            "No trades found for this Trading DNA period. Import trades before generating analysis.",
            "## [**HTTP 503 Service Unavailable**](help.md)", "[__](#empty)", "[ \u2060 ](path(a) \"title\")",
            "[**\u200d**][ref]\n[ref]: /hidden", "> ```json\n```", "1. \u200b\n2. ** **"})
    void neverPublishUnavailableNarrativeOrListItem(String bad) {
        var node = mapper.createObjectNode().put("grade", "A").put("riskScore", 90).put("summary", bad);
        node.putArray("improvementPlan").add("Wait for the retest.");
        assertThrows(UsableAnalysis.Rejected.class, () -> parse(node.toString()));
        node.put("summary", "Wait for the close.");
        node.putArray("improvementPlan").add(bad);
        assertThrows(UsableAnalysis.Rejected.class, () -> parse(node.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"The breakout failed because price closed back inside the range.",
            "Your risk management was consistent despite the loss.",
            "The setup became invalid following the opposing displacement.",
            "Volume confirmation was unavailable, so reduce conviction in this interpretation.",
            "Correct the entry error, then try again.", "ES −0.25R", "Riesgo bajo.", "Risque maîtrisé.",
            "\u200fخفّض المخاطر.", "घाटा घटाउनुहोस्।", "जोखिम घटाएँ।", "减仓", "待つ", "**MNQ** +1.2R · 目標 $25.50",
            "The breakout failed after the 9:45 candle closed below support.",
            "Volume data was unavailable, so this conclusion is limited.", "Do not immediately retry a failed breakout.",
            "503", "Wait for price to reclaim 5030 before considering another entry.", "MES −0.5R",
            "HTTP 503 interrupted quotes. Verify open NQ orders before resuming.", "[Scale out](plan.md)", "No mistakes.", "[ ](ignored) [Hold the stop](plan.md)"})
    void preserveOriginalText(String text) {
        var node = mapper.createObjectNode().put("grade", "B").put("riskScore", 80).put("summary", text);
        node.putArray("improvementPlan").add(text);
        assertEquals(node, parse(node.toString()));
    }

    @Test
    void rejectExplicitFailureSignalsEvenWithOtherContent() throws Exception {
        var root = mapper.readTree("""
            {"choices":[{"finish_reason":"stop","message":{"content":"analysis"}}],"error":{"code":401}}
            """);
        assertThrows(UsableAnalysis.Rejected.class, () -> UsableAnalysis.content(root));
        assertThrows(UsableAnalysis.Rejected.class, () -> parse(null));
        for (var signal : new String[]{"\"status\":\"failed\"", "\"fallback\":true", "\"success\":false",
                "\"refusal\":\"unavailable\"", "\"aiGenerated\":false"}) {
            String json = "{\"summary\":\"Wait\",\"grade\":\"B\",\"improvementPlan\":[\"Pause\"],\"riskScore\":80," + signal + "}";
            assertThrows(UsableAnalysis.Rejected.class, () -> parse(json));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "statusCode", "status_code", "httpStatus"})
    void rejectFailureMetadataAtEveryResponseBoundary(String field) throws Exception {
        var payload = mapper.createObjectNode().put("grade", "B").put("summary", "Wait.").put("riskScore", 75);
        payload.putArray("improvementPlan").add("Scale out.");
        var root = mapper.createObjectNode();
        var choice = root.putArray("choices").addObject().put("finish_reason", "stop");
        var message = choice.putObject("message").put("content", payload.toString());
        for (var layer : java.util.List.of(root, choice, message)) {
            layer.put(field, 503);
            assertThrows(UsableAnalysis.Rejected.class, () -> UsableAnalysis.content(root));
            layer.put(field, 200);
            assertEquals(payload, parse(UsableAnalysis.content(root)));
        }
        payload.put(field, "HTTP 503");
        assertThrows(UsableAnalysis.Rejected.class, () -> parse(payload.toString()));
    }

    @Test
    void malformedProviderEnvelopesAreNotRetryableTransportErrors() {
        for (String raw : new String[]{null, "", "{}", "null", "{\"choices\":[", "{\"choices\":[],\"choices\":[]}",
                "{\"choices\":[]} {}", "{\"error\":\"failure\"}"}) {
            assertThrows(UsableAnalysis.Rejected.class, () ->
                    UsableAnalysis.content(UsableAnalysis.readObject(mapper, raw)));
        }
    }

    // Snapshot of application notices, parameter examples and nearby legitimate coaching.
    // Read the fixture independently of the production matcher, without trimming the text.
    static Stream<String> applicationMessages() throws IOException {
        try (var input = UsableAnalysisTests.class.getResourceAsStream("/usable-analysis-notices.tsv")) {
            assertNotNull(input);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).lines();
        }
    }

    @ParameterizedTest
    @MethodSource("applicationMessages")
    void classifyCompleteNarrative(String row) {
        String[] pair = row.split("\t", 2);
        assertEquals(2, pair.length);
        var payload = mapper.createObjectNode().put("summary", pair[1]).put("grade", "B").put("riskScore", 70);
        payload.putArray("improvementPlan").add(pair[1]);
        switch (pair[0]) {
            case "keep" -> assertEquals(payload, parse(payload.toString()));
            case "reject" -> assertThrows(UsableAnalysis.Rejected.class, () -> parse(payload.toString()));
            default -> fail("Unknown disposition");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Too many requests.", "Rate limit exceeded.", "HTTP 429 Too Many Requests",
            "Service temporarily unavailable.", "Temporary provider failure.",
            "We couldn't generate your analysis.", "An error occurred while generating your review.",
            "Your request could not be processed."})
    void rejectComposedNoticesEvenInOneRequiredField(String failure) {
        for (String instruction : new String[]{"Please wait and try again.", "Try again later.",
                "Please wait and retry.", "Please wait before trying again.", "Please wait a moment and try again.",
                "Please try again.", "Please retry.", "Please wait, then retry in 30 seconds.",
                "Please wait and submit your request again.", "Please wait 5s before you try again.", "Please retry after a short delay.",
                "Wait a few moments before retrying.", "Please wait a minute or two and try again."}) {
            String message = failure + " " + instruction;
            neverPublishUnavailableNarrativeOrListItem(message);
            neverPublishUnavailableNarrativeOrListItem("  > **" + failure.toUpperCase(java.util.Locale.ROOT)
                    + "**\n\t" + instruction.replace(" ", " \u2060  ") + "  ");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Please wait for 2 minutes and 15 seconds before retrying.",
            "Please wait 1 minute and 30 seconds before trying again.",
            "Please retry after 2 hours and 10 minutes.",
            "Please wait 2 minutes, 15 seconds before retrying.",
            "Please wait 1 hour, 2 minutes and 15 seconds before retrying.",
            "Too many requests. Wait 30 seconds and try again.",
            "Please wait 2 minutes and 15 seconds and retry.",
            "Please wait 1 hour and 2 minutes and 15 seconds and then try again.",
            "Retry in 2 mins\t15 secs.",
            "Please wait ２ minutes\u00a0and\u2060 １５ seconds before retrying.",
            "Please retry after a short delay."})
    void rejectCompleteRetryInstructions(String notice) {
        neverPublishUnavailableNarrativeOrListItem(notice);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Wait 2 minutes and 15 seconds after the stop before reassessing.",
            "Wait 2 minutes and 15 seconds before reassessing the setup.",
            "Wait for the next 5-minute candle and confirm displacement.",
            "Wait 20 minutes after a loss and review your trading plan.",
            "Wait 1 hour and 30 minutes before evaluating the next session.",
            "Wait 2 minutes and 15 seconds before entering another trade.",
            "Your previous entry failed because you entered before confirmation.",
            "Do not retry the setup until price returns to the FVG.",
            "Please wait for 2 minutes and 15 seconds before retrying the breakout.",
            "Please wait 2 minutes and watch the tape.",
            "Please wait 2 minutes and 15 ticks before retrying."})
    void preserveDurationAndRetryAdvice(String advice) {
        preserveOriginalText(advice);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Wait.", "Wait 20 minutes.", "No trade.", "Please wait for VWAP.",
            "Wait for the 9:45 candle to close before entering.",
            "Wait for a confirmed one-minute IFVG before taking another short.",
            "Your first trade failed because displacement was insufficient.",
            "Do not try again until price revisits the five-minute FVG.",
            "Wait 20 minutes after a losing trade before reassessing.",
            "You reached your daily loss limit. Stop trading for the session.",
            "Wait for price to sweep PDL before considering a reversal.",
            "The market was choppy. Waiting was the correct decision.",
            "Your entry was invalid because the confirmation candle had a large upper wick.",
            "Volume data was unavailable, but the price-action evidence supported your decision.",
            "Too many requests. Please wait and try again only after price reclaims PDH.",
            "Error. Reference ID: A12. Check the stop before retrying.",
            "Risk.", "1R", "Flat.", "**待つ**", "انتظر.", "रोक्नुहोस्।"})
    void retainActualTradingGuidance(String advice) {
        preserveOriginalText(advice);
    }

    @Test
    void boundRepeatedInstructionsWithoutTruncatingTradingAdvice() {
        String notices = "Please wait and retry. ".repeat(500);
        neverPublishUnavailableNarrativeOrListItem(notices);
        preserveOriginalText(notices + "But only after ES retests VWAP.");
    }

    private JsonNode parse(String s) {
        return UsableAnalysis.parse(mapper, s, JsonNode.class, "summary grade", "improvementPlan", "riskScore");
    }
}
