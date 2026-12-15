package com.aaa.collector.stock.supply;

import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.observability.BatchMetrics;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.StockRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.function.BiFunction;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 국내 수급 수집 진입점 — 체인용 2종(투자자·공매도)과 신용잔고 단독 진입점 (REQ-BATCH2-005, SPEC-COLLECTOR-AFTERMKT-001
 * REQ-AMK-002).
 *
 * <p>{@link #collectAll}은 스케줄러 인라인 체인(T8)이 일봉 수집 + {@code stream:daily:complete} 발행 후 호출한다. 활성
 * 관심종목을 1회 조회하여 2종이 공유하고(중복 조회 회피), 고정 순서(투자자 매매동향 → 공매도)로 종(種)별 순차 수집한다.
 *
 * <p>{@link #collectCreditBalance}는 신용잔고 독립 트리거({@link CreditBalanceScheduler})가 호출한다. 신용잔고는 체인에서
 * 인라인 호출되지 않는다(D-2).
 *
 * <p>각 종 수집 예외를 종 단위로 격리(catch·로그)하여 한 종 실패가 다음 종을 막지 않는다(REQ-BATCH2-062 가시성).
 */
@Slf4j
@Service
@RequiredArgsConstructor
// @MX:ANCHOR: [AUTO] 국내 수급 수집 진입점 — 체인용 2종·신용잔고 단독, 활성종목 공유·고정순서·종 단위 예외 격리
// @MX:REASON: SPEC-COLLECTOR-BATCH-002 REQ-BATCH2-005,-010,-062 — 스케줄러 인라인 체인(T8)·신용잔고 독립
// 스케줄러·CatchUp 재실행 경로가 호출. SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002로 신용잔고 분리
// @MX:SPEC: SPEC-COLLECTOR-BATCH-002
public class DomesticSupplyDemandCollectionService {

    /** 배치 계측 라벨 접두사 — {@code kind}와 결합해 3 per-kind 라벨을 만든다 (REQ-OBSV-020/021). */
    private static final String BATCH_LABEL_PREFIX = "domestic-supply-";

    private static final String KIND_CREDIT_BALANCE = "credit-balance";

    private final MarketOpenGate marketSessionGate;
    private final StockRepository stockRepository;
    private final InvestorTrendCollectionService investorTrendService;
    private final ShortSaleCollectionService shortSaleService;
    private final CreditBalanceCollectionService creditBalanceService;
    private final BatchMetrics batchMetrics;

    /**
     * 체인용 수급 2종(투자자 → 공매도)을 고정 순서로 순차 수집한다. 신용잔고는 호출하지 않는다(REQ-AMK-002).
     *
     * <p>일일 체인은 대상일로 확정 거래일 상한 C(t)(직전 개장일)를 넘긴다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-003).
     *
     * @param today 수집 기준일(대상 거래일)
     */
    public void collectAll(LocalDate today) {
        if (!marketSessionGate.isOpenDay(today)) {
            log.debug("[supply-demand] 비개장일 — 체인용 수급 2종 수집 skip. date={}", today);
            recordChainNonOpenDaySkip();
            return;
        }
        // KIS 국내 수급 API는 미국 종목에 null-dated 빈 행을 반환 → 국내 시장(KOSPI/KOSDAQ/KRX)만 조회
        List<Stock> activeStocks = stockRepository.findAllActiveDomesticTradable();
        log.info(
                "[supply-demand] 체인용 수급 2종 수집 시작 — activeStocks={}, today={}",
                activeStocks.size(),
                today);

        runKind("investor", today, activeStocks, investorTrendService::collect);
        runKind("short-sale", today, activeStocks, shortSaleService::collect);

        log.info("[supply-demand] 체인용 수급 2종 수집 종료 — today={}", today);
    }

    /**
     * 체인이 휴장일이라 수집하지 않을 때 체인 2라벨을 0-집계로 stamp한다(REQ-XR-008, SPEC-COLLECTOR-AFTERMKT-002
     * REQ-AM2-004).
     *
     * <p>휴장일도 예정된 실행 슬롯이므로 실행 신선도 룰({@code CollectorBatchStaleExpectedRun})이 오발하지 않게 한다. 신용잔고 라벨은
     * 자체 트리거가 stamp한다.
     */
    public void recordChainNonOpenDaySkip() {
        batchMetrics.recordCompletion(BATCH_LABEL_PREFIX + "investor", 0L, 0L, 0L, 0L);
        batchMetrics.recordCompletion(BATCH_LABEL_PREFIX + "short-sale", 0L, 0L, 0L, 0L);
    }

    /**
     * 신용잔고를 단독으로 수집한다 — 신용잔고 독립 트리거 진입점(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002).
     *
     * @param today 수집 기준일
     */
    public void collectCreditBalance(LocalDate today) {
        if (!marketSessionGate.isOpenDay(today)) {
            log.debug("[supply-demand] 비개장일 — 신용잔고 수집 skip. date={}", today);
            // REQ-XR-008: 비개장일 skip은 예상된 no-op — 신용잔고 라벨을 0-집계로 stamp해 실행 신선도 룰 오발 방지
            batchMetrics.recordCompletion(BATCH_LABEL_PREFIX + KIND_CREDIT_BALANCE, 0L, 0L, 0L, 0L);
            return;
        }
        // 국내 시장(KOSPI/KOSDAQ/KRX)만 조회 — collectAll과 같은 대상 집합
        List<Stock> activeStocks = stockRepository.findAllActiveDomesticTradable();
        log.info(
                "[supply-demand] 신용잔고 수집 시작 — activeStocks={}, today={}",
                activeStocks.size(),
                today);

        runKind(KIND_CREDIT_BALANCE, today, activeStocks, creditBalanceService::collect);

        log.info("[supply-demand] 신용잔고 수집 종료 — today={}", today);
    }

    /**
     * 한 종의 수집을 실행하고 예외를 종 단위로 격리한다(REQ-BATCH2-062).
     *
     * <p>한 종 수집 예외가 다음 종을 막지 않도록 catch·로그한다.
     */
    @SuppressWarnings("PMD.AvoidCatchingGenericException") // 종 단위 예외 격리 — 한 종 실패가 다음 종을 막지 않게
    private void runKind(
            String kind,
            LocalDate today,
            List<Stock> activeStocks,
            BiFunction<LocalDate, List<Stock>, SupplyDemandResult> collector) {
        try {
            SupplyDemandResult result = collector.apply(today, activeStocks);
            // REQ-OBSV-020/021: per-kind 배치 집계 계측 — fail은 attempted-succeeded-skipped로 유도.
            long fail =
                    Math.max(0L, (long) result.attempted() - result.succeeded() - result.skipped());
            batchMetrics.recordCompletion(
                    BATCH_LABEL_PREFIX + kind,
                    result.attempted(),
                    result.succeeded(),
                    fail,
                    result.skipped());
            log.info(
                    "[supply-demand] {} 수집 완료 — attempted={}, succeeded={}, skipped={}",
                    kind,
                    result.attempted(),
                    result.succeeded(),
                    result.skipped());
        } catch (Exception e) {
            log.error("[supply-demand] {} 수집 예외 — 다음 종 계속 진행", kind, e);
        }
    }
}
