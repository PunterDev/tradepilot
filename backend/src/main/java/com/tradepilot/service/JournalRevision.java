package com.tradepilot.service;

import com.tradepilot.dto.journal.JournalResponse;
import com.tradepilot.entity.Trade;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;

// A deterministic, scope-bound read precondition, including an explicit absent-day
// state. Authentication and ownership checks still apply on every read and write.
@Component
public final class JournalRevision {
    private final SecretKeySpec key;

    public JournalRevision(@Value("${app.jwt.secret}") String secret) {
        key = new SecretKeySpec(mac(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
                .doFinal("tradepilot/journal-revision/v1".getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
    }

    private static Mac mac(SecretKeySpec key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private String sign(Object... fields) {
        Mac mac = mac(key);
        for (Object field : fields) {
            byte[] bytes = field == null ? null : field.toString().getBytes(StandardCharsets.UTF_8);
            mac.update(ByteBuffer.allocate(4).putInt(bytes == null ? -1 : bytes.length).array());
            if (bytes != null) mac.update(bytes);
        }
        return HexFormat.of().formatHex(mac.doFinal());
    }

    String day(Long owner, Long account, LocalDate date, JournalResponse row) {
        if (row == null) return sign("absent", owner, account, date);
        return sign("day", owner, account, date, row.id(), row.updatedAt(), row.mood(),
                row.setupQuality(), row.mistakes(), row.lessonLearned(), row.notes());
    }

    String trade(Long owner, Trade trade) {
        return sign("trade", owner, trade.getAccount() == null ? null : trade.getAccount().getId(),
                trade.getTradeDate(), trade.getId(), trade.getUpdatedAt(), trade.getSetup(),
                trade.getConfidence(), trade.getConfidenceRating(), trade.getEmotion(), trade.getNotes());
    }

    static void require(String expected, String supplied) {
        if (supplied == null || supplied.length() != 64 || !MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII), supplied.getBytes(StandardCharsets.US_ASCII))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Journal changed or unavailable. Reload before saving.");
        }
    }
}
