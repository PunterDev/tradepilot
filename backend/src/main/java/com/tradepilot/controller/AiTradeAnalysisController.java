package com.tradepilot.controller;

import com.tradepilot.dto.ai.AiTradeAnalysisJobResponse;
import com.tradepilot.entity.User;
import com.tradepilot.service.AiTradeAnalysisService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/ai/trade-analysis")
public class AiTradeAnalysisController {
    @org.springframework.beans.factory.annotation.Autowired
    private com.tradepilot.billing.PaidGeneration paid;

    private final AiTradeAnalysisService service;

    @GetMapping("/saved")
    public AiTradeAnalysisJobResponse saved(@AuthenticationPrincipal User user, @RequestParam Long tradeId) {
        return service.saved(user, tradeId);
    }

    @PostMapping(value = "/async", consumes = "multipart/form-data")
    public AiTradeAnalysisJobResponse startAsync(@AuthenticationPrincipal User user, @RequestPart("request") String requestJson, @RequestPart(value = "chartImage", required = false) MultipartFile chartImage) {
        return paid.admit(user, "analysis", com.tradepilot.billing.PaidGeneration.chartInput(requestJson, chartImage),
                () -> service.startAsync(user, requestJson, chartImage));
    }

    @GetMapping("/status/{analysisId}")
    public AiTradeAnalysisJobResponse getStatus(@AuthenticationPrincipal User user, @PathVariable Long analysisId) {
        return service.getStatus(user, analysisId);
    }

    @java.lang.SuppressWarnings("all")
    public AiTradeAnalysisController(final AiTradeAnalysisService service) {
        this.service = service;
    }
}
