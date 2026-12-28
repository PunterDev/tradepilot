package com.tradepilot.service;

import com.tradepilot.dto.ai.AiTradeAnalysisRequest;
import com.tradepilot.dto.ai.AiTradeAnalysisResponse;
import com.tradepilot.dto.ai.TradeSnapshot;
import com.tradepilot.dto.discipline.DisciplineEvaluationResponse;
import com.tradepilot.entity.AiTradeAnalysis;
import com.tradepilot.entity.Trade;
import com.tradepilot.repository.AiTradeAnalysisRepository;
import com.tradepilot.repository.TradeRepository;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.tradepilot.billing.AsyncAiCreditService;
import com.tradepilot.billing.AsyncAiCreditService.JobKind;
import org.springframework.util.StringUtils;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.util.List;

@Service
public class AiTradeAnalysisAsyncWorker {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiTradeAnalysisAsyncWorker.class);
    private final AsyncAiCreditService asyncCredits;
    private final AiTradeAnalysisRepository repository;
    private final TradeRepository tradeRepository;
    private final AiTradeAnalysisGeneratorService generatorService;
    private final AiTradeAnalysisMapper mapper;
    private final DisciplineEngineService disciplineEngineService;

    @Async("aiTaskExecutor")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void generateAsync(long debitId, Long analysisId, AiTradeAnalysisRequest request, byte[] imageBytes, String mimeType) {
        if (!asyncCredits.claim(debitId, JobKind.TRADE_ANALYSIS, analysisId)) {
            return;
        }
        try {
            AiTradeAnalysis entity = repository.findById(analysisId).orElseThrow();
            AiTradeAnalysisResponse response = generatorService.generate(request, imageBytes, mimeType);
            if (response == null || !StringUtils.hasText(response.getSummary())) {
                throw new IllegalStateException("AI trade analysis returned no usable summary");
            }
            DailyAggregate dailyAggregate = getDailyAggregate(entity.getUserId(), request);
            asyncCredits.complete(debitId, JobKind.TRADE_ANALYSIS, analysisId, () -> {
                DisciplineEvaluationResponse discipline = disciplineEngineService.evaluateAndPersist(
                        entity.getUserId(), request.getTradeId(), request.getTrade(), response,
                        dailyAggregate.tradeCount(), dailyAggregate.pnl());
                response.setDisciplineScore(discipline.getDisciplineScore());
                response.setViolations(discipline.getViolations());
                mapper.fillCompletedEntity(entity, response);
                repository.save(entity);
            });
        } catch (Exception ex) {
            log.error("Async AI trade analysis failed. analysisId={}", analysisId, ex);
            asyncCredits.fail(debitId, JobKind.TRADE_ANALYSIS, analysisId);
        }
    }

    private DailyAggregate getDailyAggregate(Long userId, AiTradeAnalysisRequest request) {
        if (request == null || request.getTradeId() == null) {
            return fromSnapshot(request == null ? null : request.getTrade());
        }
        return tradeRepository.findById(request.getTradeId()).filter(trade -> trade.getUser() != null && userId.equals(trade.getUser().getId())).map(this::getPersistedDailyAggregate).orElseGet(() -> fromSnapshot(request.getTrade()));
    }

    private DailyAggregate getPersistedDailyAggregate(Trade trade) {
        List<Trade> sameDayTrades = tradeRepository.findByUserAndTradeDateBetweenOrderByTradeDateDesc(trade.getUser(), trade.getTradeDate(), trade.getTradeDate());
        if (trade.getAccount() != null) {
            Long accountId = trade.getAccount().getId();
            sameDayTrades = sameDayTrades.stream().filter(dayTrade -> dayTrade.getAccount() != null && accountId.equals(dayTrade.getAccount().getId())).toList();
        }
        double dailyPnl = sameDayTrades.stream().map(Trade::getPnlAmount).map(value -> value == null ? BigDecimal.ZERO : value).reduce(BigDecimal.ZERO, BigDecimal::add).doubleValue();
        return new DailyAggregate(sameDayTrades.size(), dailyPnl);
    }

    private DailyAggregate fromSnapshot(TradeSnapshot trade) {
        double pnl = trade == null || trade.getPnl() == null ? 0.0 : trade.getPnl();
        return new DailyAggregate(trade == null ? 0 : 1, pnl);
    }


    private record DailyAggregate(int tradeCount, double pnl) {
    }

    @java.lang.SuppressWarnings("all")
    public AiTradeAnalysisAsyncWorker(AsyncAiCreditService asyncCredits, final AiTradeAnalysisRepository repository, final TradeRepository tradeRepository, final AiTradeAnalysisGeneratorService generatorService, final AiTradeAnalysisMapper mapper, final DisciplineEngineService disciplineEngineService) {
        this.asyncCredits = asyncCredits;
        this.repository = repository;
        this.tradeRepository = tradeRepository;
        this.generatorService = generatorService;
        this.mapper = mapper;
        this.disciplineEngineService = disciplineEngineService;
    }
}
