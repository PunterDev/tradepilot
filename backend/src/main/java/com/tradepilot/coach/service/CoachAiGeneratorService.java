package com.tradepilot.coach.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.billing.UsableAnalysis;
import com.tradepilot.config.OpenAiProperties;
import com.tradepilot.coach.dto.CoachAiResponse;
import com.tradepilot.coach.dto.CoachDeterministicSummary;
import com.tradepilot.coach.entity.CoachSnapshotType;
import com.tradepilot.leakdetector.dto.LeakResultDto;
import com.tradepilot.observability.ObservabilityService;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@Service
public class CoachAiGeneratorService {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CoachAiGeneratorService.class);
    private static final int MAX_RETRIES = 2;
    private static final long RETRY_DELAY_MS = 700;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final OpenAiProperties openAiProperties;
    private final CoachAiPromptBuilder promptBuilder;
    private final ObservabilityService observabilityService;

    public CoachAiResponse generate(CoachSnapshotType type, CoachDeterministicSummary summary, Long userId) throws Exception {
		return generate(type, summary, userId, null);
	}

    public CoachAiResponse generate(CoachSnapshotType type, CoachDeterministicSummary summary, Long userId, LeakResultDto behavioralLeak) throws Exception {
        if (openAiProperties.getApiKey() == null || openAiProperties.getApiKey().isBlank()) {
            throw UsableAnalysis.failure();
        }
        return callOpenAiWithRetry(type, summary, userId, behavioralLeak);
    }

    private CoachAiResponse callOpenAiWithRetry(CoachSnapshotType type, CoachDeterministicSummary summary, Long userId, LeakResultDto behavioralLeak) throws Exception {
        Exception lastException = null;
        for (int attempt = 1; attempt <= MAX_RETRIES + 1; attempt++) {
            try {
                return callOpenAi(type, summary, attempt, userId, behavioralLeak);
            } catch (Exception e) {
                if (e instanceof UsableAnalysis.Rejected rejected) throw rejected;
                lastException = e;
                log.warn("Coach AI generation failed. attempt={}, maxAttempts={}", attempt, MAX_RETRIES + 1, e);
                if (attempt <= MAX_RETRIES) {
                    Thread.sleep(RETRY_DELAY_MS * attempt);
                }
            }
        }
        throw lastException;
    }

    private CoachAiResponse callOpenAi(CoachSnapshotType type, CoachDeterministicSummary summary, int attempt, Long userId, LeakResultDto behavioralLeak) throws Exception {
        Instant start = Instant.now();
        String prompt = promptBuilder.buildPrompt(type, summary, behavioralLeak);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(openAiProperties.getApiKey());
        Map<String, Object> body = Map.of("model", openAiProperties.getModel(), "messages", List.of(Map.of("role", "system", "content", promptBuilder.systemPrompt()), Map.of("role", "user", "content", prompt)), "temperature", 0.3);
        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
        ResponseEntity<String> response;
        try {
            response = restTemplate.exchange("https://api.openai.com/v1/chat/completions", HttpMethod.POST, entity, String.class);
        } catch (Exception ex) {
            observabilityService.recordAiCall(userId, type.name() + "_COACH", openAiProperties.getModel(), 0, 0, 0, Duration.between(start, Instant.now()).toMillis(), false);
            throw ex;
        }
        long elapsedMs = Duration.between(start, Instant.now()).toMillis();
        JsonNode root = UsableAnalysis.readObject(objectMapper, response.getBody());
        JsonNode usage = root.path("usage");
        int promptTokens = usage.path("prompt_tokens").asInt(0);
        int completionTokens = usage.path("completion_tokens").asInt(0);
        int totalTokens = usage.path("total_tokens").asInt(0);
        log.info("Coach AI response received. attempt={}, elapsedMs={}, totalTokens={}", attempt, elapsedMs, totalTokens);
        observabilityService.recordAiCall(userId, type.name() + "_COACH", openAiProperties.getModel(), promptTokens, completionTokens, totalTokens, elapsedMs, true);
        String content = UsableAnalysis.content(root);
        return UsableAnalysis.parse(objectMapper, content, CoachAiResponse.class,
                "headline emotionalPattern bestBehavior biggestMistake bestSetup avoidNextSession nextSessionFocus riskNote disciplineNote oneRuleForNextSession",
                "", "");
    }

    @java.lang.SuppressWarnings("all")
    public CoachAiGeneratorService(final RestTemplate restTemplate, final ObjectMapper objectMapper, final OpenAiProperties openAiProperties, final CoachAiPromptBuilder promptBuilder, final ObservabilityService observabilityService) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.openAiProperties = openAiProperties;
        this.promptBuilder = promptBuilder;
        this.observabilityService = observabilityService;
    }
}
