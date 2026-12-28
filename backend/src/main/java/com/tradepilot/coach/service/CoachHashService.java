package com.tradepilot.coach.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.coach.dto.CoachDeterministicSummary;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Service
public class CoachHashService {
    private final ObjectMapper objectMapper;

    public String hash(CoachDeterministicSummary summary) {
        return digest(toJson(summary));
    }

    boolean isPriorFormat(String json) {
        if (json == null || json.isBlank()) return false;
        try {
            return !objectMapper.readTree(json).has("unpricedTrades");
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot validate the existing Coach summary", ex);
        }
    }

    boolean matchesPrior(CoachDeterministicSummary previous, String storedJson, String storedHash) {
        if (!digest(storedJson).equals(storedHash)) {
            throw new IllegalStateException("Cannot verify the existing Coach summary");
        }
        java.util.Map<String, Object> old = objectMapper.convertValue(previous,
                new com.fasterxml.jackson.core.type.TypeReference<java.util.LinkedHashMap<String, Object>>() {});
        old.keySet().removeAll(java.util.List.of("averageWinner", "averageLoser", "expectancy", "unpricedTrades", "longPricedTrades", "shortPricedTrades"));
        return toJson(old).equals(storedJson);
    }

    private String digest(String json) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] encodedHash = digest.digest(json.getBytes(StandardCharsets.UTF_8));
            return toHex(encodedHash);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to generate coach review hash", e);
        }
    }

    public String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize coach object", e);
        }
    }

    private String toHex(byte[] hash) {
        StringBuilder hex = new StringBuilder();
        for (byte b : hash) {
            String hexValue = Integer.toHexString(255 & b);
            if (hexValue.length() == 1) {
                hex.append('0');
            }
            hex.append(hexValue);
        }
        return hex.toString();
    }

    @java.lang.SuppressWarnings("all")
    public CoachHashService(final ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }
}
