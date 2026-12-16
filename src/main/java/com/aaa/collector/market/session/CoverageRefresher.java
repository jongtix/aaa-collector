package com.aaa.collector.market.session;

import com.aaa.collector.backfill.BackfillDensityCalculator;
import com.aaa.collector.backfill.BackfillDensityCalculator.StockDensityInput;
import com.aaa.collector.backfill.BackfillStatus;
import com.aaa.collector.backfill.BackfillStatusRepository;
import com.aaa.collector.observability.BackfillDensityMetrics;
import com.aaa.collector.observability.CoverageMetrics;
import com.aaa.collector.observability.WatermarkSeries;
import com.aaa.collector.schedule.BatchCrons;
import com.aaa.collector.stock.DailyOhlcvRepository;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.StockRepository;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 일봉 데이터 커버리지 일1회(deadline 직후) 계산 (SPEC-OBSV-WATERMARK-001 REQ-WM-010/011).
 *
 * <p>daily-ohlcv-krx/us에 한해 활성 유니버스({@link StockRepository#findAllActiveDomesticTradable()}/{@link
 * StockRepository#findAllActiveOverseasTradable()}가 이미 지수·비대상 시장을 제외한 종목만 반환) 대비 expected_watermark
 * 날짜 행 보유 종목 비율을 계산한다. 국내(KRX) 유니버스는 STOCK·ETF·ETN·COMMODITY를 포함하고(§3 실측 이후
 * SPEC-COLLECTOR-ASSETSCOPE-001 REQ-ASSETSCOPE-008로 ETN 6종·금현물 1종 추가 편입), 미국(US) 유니버스는
 * ETN·COMMODITY가 전부 KOSPI 시장이라 시장 필터로 자동 배제되어 실질적으로 STOCK·ETF만 반환한다. 밀도가 검증되지 않은 다른 시리즈는 커버리지 룰을
 * 만들지 않는다(CR-02).
 *
 * <p>패키지 위치: {@code market.session} — {@link MarketSessionGate}({@code confirmedTradeDate()})와
 * {@link UsMarketSessionGate}({@code computeExpectedTradeDate()})에 의존하므로 {@code observability} 패키지에
 * 두면 {@code kis → observability → market → kis} 순환 의존이 발생한다(MdcArchitectureTest). market 슬라이스는 이미
 * kis에 의존하므로 이 클래스는 market → observability 방향으로만 의존한다.
 */
// @MX:NOTE: [AUTO] 커버리지 게이지 일1회 계산 진입점
// @MX:REASON: SPEC-OBSV-WATERMARK-001 REQ-WM-010/011
@Slf4j
@Component
@RequiredArgsConstructor
public class CoverageRefresher {

    /**
     * KRX 커버리지 계산 시각 = 국내 일봉 체인 실행 시각 T(R) + 35분(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-007(a),
     * SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-012). 35분은 체인 소요 p95 + 10분 여유를 덮는 값이다 — p95 + 10분이 35분을
     * 넘으면 값을 바꾸기 전에 사용자에게 올린다.
     */
    private static final int KRX_COVERAGE_DELAY_MINUTES = 35;

    private static final int KRX_COVERAGE_MINUTE_OF_DAY =
            BatchCrons.DOMESTIC_DAILY_CHAIN_HOUR * 60
                    + BatchCrons.DOMESTIC_DAILY_CHAIN_MINUTE
                    + KRX_COVERAGE_DELAY_MINUTES;

    /**
     * KRX 커버리지 계산 cron — 매일 07:35 KST(체인 07:00 + 35분). 체인 시·분 상수에서 파생한 컴파일 타임 상수라 체인 cron과 함께
     * 움직인다(REQ-AM2-002). 자정을 넘기는 시각(체인 23:25 이후)은 표현하지 못한다.
     */
    static final String KRX_CRON =
            "0 "
                    + KRX_COVERAGE_MINUTE_OF_DAY % 60
                    + " "
                    + KRX_COVERAGE_MINUTE_OF_DAY / 60
                    + " * * *";

    /** US 커버리지 계산 cron — 16:00 ET 마감 + 4h deadline(20:00 ET) 이후 KST 아침. */
    static final String US_CRON = "0 0 10 * * *";

    /**
     * 미국 KIS 일봉 데이터 고정 하한 벽 (SPEC-COLLECTOR-BACKFILL-010 §1.3). 미국은 {@code max(listed_date, 이 벽)}이
     * 항상 신뢰 가능한 하한이다(REQ-150/-154) — {@code listed_date} NULL 또는 벽 이하면 벽 자체, 벽보다 위면 listed_date가
     * floor이나 그 경우도 벽보다 상위이므로 여전히 "값이 존재"한다(신뢰도 판별은 게이트 로직 전용, 게이지 A는 값 존재만으로 충분).
     */
    private static final LocalDate US_DATA_WALL = LocalDate.of(2007, 8, 20);

    private static final String DAILY_OHLCV = "daily_ohlcv";
    private static final String TARGET_TYPE_STOCK = "STOCK";

    private final MarketSessionGate marketSessionGate;
    private final UsMarketSessionGate usMarketSessionGate;
    private final StockRepository stockRepository;
    private final DailyOhlcvRepository dailyOhlcvRepository;
    private final CoverageMetrics coverageMetrics;
    private final BackfillStatusRepository backfillStatusRepository;
    private final BackfillDensityMetrics densityMetrics;
    private final TransactionTemplate transactionTemplate;

    /**
     * KRX 일봉 커버리지·밀도 게이지를 계산해 반영한다(REQ-WM-010, REQ-BACKFILL-154/-155).
     *
     * <p>커버리지 분모 기준일은 확정 거래일 상한 C(t)다 — 그날 07:00 체인이 적재한 거래일을 잰다(SPEC-COLLECTOR-AFTERMKT-002
     * REQ-AM2-012). C(t)를 계산할 수 없으면 공유 게이지 기준일로 대체하지 않고 계산을 건너뛴다.
     */
    @Scheduled(cron = KRX_CRON, zone = "Asia/Seoul")
    public void refreshKrxCoverage() {
        List<Stock> universe = stockRepository.findAllActiveDomesticTradable();
        refreshDensity(WatermarkSeries.DAILY_OHLCV_KRX, universe, false);

        Optional<LocalDate> confirmed = marketSessionGate.confirmedTradeDate();
        if (confirmed.isEmpty()) {
            log.warn("[coverage] KRX 확정 거래일 상한 C(t) 계산 불가 — 커버리지 계산 스킵");
            return;
        }
        refresh(WatermarkSeries.DAILY_OHLCV_KRX, confirmed.get(), universe);
    }

    /**
     * US 일봉 커버리지·밀도 게이지를 계산해 반영한다(REQ-WM-010, REQ-BACKFILL-154/-155).
     *
     * <p>커버리지 분모 기준일은 {@link UsMarketSessionGate#computePriorTradeDate()}(직전 개장일)를 사용한다 — D+2 적재
     * 지연에 정합하도록 후퇴된 단일 소스를 신규 일봉 기대 게이지와 공유한다(SPEC-OBSV-WATERMARK-002 §3.2 Decision 3,
     * REQ-WM2-005).
     */
    @Scheduled(cron = US_CRON, zone = "Asia/Seoul")
    public void refreshUsCoverage() {
        List<Stock> universe = stockRepository.findAllActiveOverseasTradable();
        refreshDensity(WatermarkSeries.DAILY_OHLCV_US, universe, true);

        LocalDate priorTradeDate = usMarketSessionGate.computePriorTradeDate();
        if (priorTradeDate == null) {
            log.warn("[coverage] US 직전 개장일 미산출 — 커버리지 계산 스킵");
            return;
        }
        refresh(WatermarkSeries.DAILY_OHLCV_US, priorTradeDate, universe);
    }

    /**
     * 과거 데이터 밀도 게이지 A(하한 미달)·B(내부 구멍)를 계산한다 (SPEC-COLLECTOR-BACKFILL-010 REQ-BACKFILL-154/-155,
     * §4.3).
     *
     * <p>게이지 A는 신뢰 가능한 하한이 있는 종목만 모집단에 포함한다 — 미국은 항상(벽 상수), 국내는 검증 기준선(REQ-152)이 있는 종목만(DP-1 미확정 시
     * 분기 B 기본, MA-01 레거시 무신호 오탐 차단). 게이지 B는 신뢰 하한이 불필요하며 레거시 포함 전 종목을 감시한다.
     */
    // @MX:NOTE: [AUTO] 밀도 게이지 A(하한 미달)·B(내부 구멍) 계산 진입점 — 기대 최과거 = max(listed_date, ...)
    // @MX:REASON: SPEC-COLLECTOR-BACKFILL-010 REQ-BACKFILL-154/-155
    // @MX:SPEC: SPEC-COLLECTOR-BACKFILL-010
    private void refreshDensity(WatermarkSeries series, List<Stock> universe, boolean overseas) {
        if (universe.isEmpty()) {
            densityMetrics.setBelowFloorCount(series, 0);
            densityMetrics.setInternalGapCount(series, 0);
            return;
        }
        Set<Long> stockIds = universe.stream().map(Stock::getId).collect(Collectors.toSet());
        // PMD.UseConcurrentHashMap: 메서드 로컬 스코프 — 단일 스레드(cron)에서 생성·소비되며 외부로 노출되지 않는다.
        // ConcurrentHashMap은 null 키를 거부하나 stock_id는 도메인상 non-null이 보장되지 않는 테스트 픽스처와
        // 충돌하므로 HashMap을 유지한다.
        @SuppressWarnings("PMD.UseConcurrentHashMap")
        Map<Long, Object[]> minMaxCountByStockId = new HashMap<>();
        for (Object[] row : dailyOhlcvRepository.findMinMaxCountByStockIds(stockIds)) {
            minMaxCountByStockId.put((Long) row[0], row);
        }
        List<LocalDate> calendar = dailyOhlcvRepository.findDistinctTradeDatesByStockIds(stockIds);

        // REQ-159/160: listed_date 하향 보정 + 표적 backfill_status 리셋 — 게이지 A 카운트보다 먼저 적용해
        // 같은 cron 실행 내에서 게이지 A가 이미 정정된 floor로 계산되게 한다(§4.5).
        for (Stock stock : universe) {
            Object[] row = minMaxCountByStockId.get(stock.getId());
            if (row != null) {
                correctListedDateAndReset(stock, (LocalDate) row[1]);
            }
        }

        List<StockDensityInput> inputs =
                universe.stream()
                        .map(stock -> toDensityInput(stock, minMaxCountByStockId, overseas))
                        .filter(input -> input.minTradeDate() != null)
                        .toList();

        long belowFloor = BackfillDensityCalculator.countBelowFloor(inputs);
        long internalGap = BackfillDensityCalculator.countInternalGaps(inputs, calendar);
        densityMetrics.setBelowFloorCount(series, belowFloor);
        densityMetrics.setInternalGapCount(series, internalGap);
        log.info(
                "[density] series={}, belowFloor={}, internalGap={}, universe={}",
                series.seriesLabel(),
                belowFloor,
                internalGap,
                universe.size());
    }

    /**
     * {@code listed_date} 자동 하향 보정 + 표적 {@code backfill_status} 리셋을 원자적으로 수행한다
     * (SPEC-COLLECTOR-BACKFILL-010 REQ-BACKFILL-159/-160, §4.5).
     *
     * <p>[HARD] 보정과 리셋은 반드시 같은 트랜잭션으로 묶는다 — 따로 커밋하다 리셋이 실패하면 보정된 {@code listed_date}가 다음 cron의 재감지
     * 조건({@code MIN(trade_date) < listed_date})을 스스로 소멸시켜 영구 고아 상태가 된다. {@code @Scheduled} 메서드 자체는
     * non-tx로 유지하고(장시간 커넥션 점유 방지), 보정이 필요한 종목별로만 작은 트랜잭션 단위를 연다.
     *
     * <p>먼저 호출자의(detached) {@code stock} 인스턴스에 하향 전용 가드를 직접 적용해 이번 cron 실행 내 게이지 A/B 계산이 정정된 {@code
     * listed_date}를 즉시 반영하게 한다(§4.5 "이후 게이지 A/B 계산은 정정된 floor 사용"). 실제 영속은 managed 인스턴스로 별도 조회해
     * 수행한다.
     *
     * @param stock 활성 유니버스에서 로드된(detached) 종목 — 보정 시 이 인스턴스도 즉시 갱신된다
     * @param minTradeDate 이미 저장된 {@code daily_ohlcv}의 {@code MIN(trade_date)}
     */
    // @MX:SPEC: SPEC-COLLECTOR-BACKFILL-010
    private void correctListedDateAndReset(Stock stock, LocalDate minTradeDate) {
        if (!stock.correctListedDateDownTo(minTradeDate)) {
            return; // 하향 보정 불필요 — 표적 리셋도 없음(보정↔리셋 인과 결합)
        }
        transactionTemplate.executeWithoutResult(
                tx -> {
                    stockRepository
                            .findById(stock.getId())
                            .ifPresent(managed -> managed.correctListedDateDownTo(minTradeDate));
                    // REQ-160: 보정된 종목의 GROUP_A daily_ohlcv backfill_status만 표적 리셋
                    // (corporate_events*·GROUP_B·미보정 종목 무영향)
                    backfillStatusRepository
                            .findByTargetTypeAndTargetCodeAndDataTable(
                                    TARGET_TYPE_STOCK, stock.getSymbol(), DAILY_OHLCV)
                            .ifPresent(BackfillStatus::resetForReprocess);
                });
        log.info(
                "[density] listed_date 하향 보정 + 표적 리셋 — symbol={}, correctedTo={}",
                stock.getSymbol(),
                minTradeDate);
    }

    private StockDensityInput toDensityInput(
            Stock stock, Map<Long, Object[]> minMaxCountByStockId, boolean overseas) {
        Object[] row = minMaxCountByStockId.get(stock.getId());
        if (row == null) {
            return new StockDensityInput(null, null, 0, null);
        }
        LocalDate min = (LocalDate) row[1];
        LocalDate max = (LocalDate) row[2];
        int count = ((Number) row[3]).intValue();
        LocalDate trustedFloor = resolveTrustedFloor(stock, overseas);
        return new StockDensityInput(min, max, count, trustedFloor);
    }

    /**
     * 신뢰 가능한 기대 최과거일(trusted floor)을 산정한다.
     *
     * <p>미국: {@code max(listed_date, 2007-08-20 벽)}(wallFloor)이 항상 신뢰 하한의 기저이므로 값이 항상
     * 존재한다(REQ-154). 여기에 더해 검증 기준선({@code verified_at IS NOT NULL} 완료의 {@code
     * last_collected_date})이 존재하면 {@code max(wallFloor, verifiedBaseline)}으로 상향한다 — 백필 서브시스템이 KIS
     * 아카이브 소진(더 이상 과거 데이터 없음)을 실측으로 검증한 종목은 그 실측 기준선이 벽/listed_date보다 신뢰도가 높으므로 게이지 A 오탐(#96)을 막는다.
     * 검증 기준선이 없으면(레거시 미검증 완료 포함) 종전과 동일하게 wallFloor를 그대로 사용한다 — 검증 기준선이 wallFloor보다 과거일 수는 있으나 그 경우
     * wallFloor보다 하향하지 않는다(REQ-154 "항상 신뢰 하한 존재" 불변 유지).
     *
     * <p>국내: 검증 기준선만 신뢰 가능 — 없으면 {@code null}(모집단 제외, MA-01 레거시 무신호 오탐 차단, §7 DP-1 분기 B 기본).
     */
    // @MX:NOTE: [AUTO] 해외는 max(wallFloor, verifiedBaseline), 국내는 검증 기준선 단독 — 신뢰 하한 산정 분기점
    // @MX:SPEC: SPEC-COLLECTOR-BACKFILL-010
    private LocalDate resolveTrustedFloor(Stock stock, boolean overseas) {
        if (overseas) {
            LocalDate listed = stock.getListedDate();
            LocalDate wallFloor =
                    listed == null || listed.isBefore(US_DATA_WALL) ? US_DATA_WALL : listed;
            return backfillStatusRepository
                    .findVerifiedBaseline(TARGET_TYPE_STOCK, stock.getSymbol(), DAILY_OHLCV)
                    .map(
                            verifiedBaseline ->
                                    verifiedBaseline.isAfter(wallFloor)
                                            ? verifiedBaseline
                                            : wallFloor)
                    .orElse(wallFloor);
        }
        return backfillStatusRepository
                .findVerifiedBaseline(TARGET_TYPE_STOCK, stock.getSymbol(), DAILY_OHLCV)
                .orElse(null);
    }

    private void refresh(WatermarkSeries series, LocalDate expected, List<Stock> universe) {
        if (universe.isEmpty()) {
            coverageMetrics.setRatio(series, 0.0);
            return;
        }
        Set<Long> stockIds = universe.stream().map(Stock::getId).collect(Collectors.toSet());
        long covered =
                dailyOhlcvRepository.countDistinctStockIdsByTradeDateAndStockIdIn(
                        expected, stockIds);
        double ratio = (double) covered / universe.size();
        coverageMetrics.setRatio(series, ratio);
        log.info(
                "[coverage] series={}, expected={}, covered={}, universe={}, ratio={}",
                series.seriesLabel(),
                expected,
                covered,
                universe.size(),
                ratio);
    }
}
