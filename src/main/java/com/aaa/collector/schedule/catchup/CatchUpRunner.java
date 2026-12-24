package com.aaa.collector.schedule.catchup;

import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.macro.MacroExternalScheduler;
import com.aaa.collector.macro.MacroIndicatorRepository;
import com.aaa.collector.market.MarketBatchScheduler;
import com.aaa.collector.market.MarketIndicatorRepository;
import com.aaa.collector.market.enums.IndicatorCode;
import com.aaa.collector.observability.BatchLastLoadRepository;
import com.aaa.collector.schedule.BatchCrons;
import com.aaa.collector.stock.AnalystEstimateRepository;
import com.aaa.collector.stock.CreditBalanceRepository;
import com.aaa.collector.stock.DailyOhlcvRepository;
import com.aaa.collector.stock.FinancialRepository;
import com.aaa.collector.stock.InvestorTrendRepository;
import com.aaa.collector.stock.ShortSaleDomesticRepository;
import com.aaa.collector.stock.ShortSaleOverseasRepository;
import com.aaa.collector.stock.daily.DomesticDailyOhlcvScheduler;
import com.aaa.collector.stock.daily.OverseasDailyOhlcvScheduler;
import com.aaa.collector.stock.enums.Market;
import com.aaa.collector.stock.etf.EtfRepresentativeHistoryRepository;
import com.aaa.collector.stock.etf.EtfRepresentativeScheduler;
import com.aaa.collector.stock.fundamental.FinancialRatioScheduler;
import com.aaa.collector.stock.fundamental.InvestOpinionScheduler;
import com.aaa.collector.stock.shortsale.overseas.ShortSaleOverseasScheduler;
import com.aaa.collector.stock.supply.CreditBalanceScheduler;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * 재시작 후 누락 배치를 즉시 재실행한다 (SPEC-COLLECTOR-CATCHUP-001 T4).
 *
 * <p>부팅 완료({@link ApplicationReadyEvent}) 후 Virtual Thread에서 8개 배치 단위를 순차 평가한다. readiness를 비블로킹으로
 * 유지하기 위해 별도 스레드에서 실행한다(AC-15, AC-18).
 *
 * <p>판정 3단계:
 *
 * <ol>
 *   <li>same-day: expectedLastFire가 now와 같은 날(zone 기준)인지 확인
 *   <li>grace: now &gt; expectedLastFire + graceSeconds (strict &gt;, 경계 == 는 보류)
 *   <li>stale: lastLoad &lt; expectedLastFire (INSTANT) 또는 날짜 비교 (DATE). chain은 ANY-stale
 * </ol>
 *
 * <p>단위별 try-catch로 격리하여 한 단위 예외가 전체를 막지 않는다(AC-10).
 *
 * <p>국내 일봉 체인 단위는 재실행 대상일이 확정 거래일 상한 C(t)라 KRX 캘린더가 필요하다. 캘린더 로드({@code
 * MarketSessionGateRefresher})와 이 러너는 둘 다 {@link ApplicationReadyEvent} 리스너라 순서가 정해져 있지 않으므로, 체인
 * 단위만 나머지 단위를 모두 평가한 뒤 첫 캘린더 로드 시도가 끝나기를 상한까지 기다렸다가 평가한다. 시간을 넘기면 계산 불가 건너뜀으로 처리한다
 * (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-008).
 *
 * <p>해외 일봉 단위는 행 생성 시각이 아니라 Redis에 남은 배치 완료 시각으로 판정한다 — 정기 배치가 정상 완료해도 백필이 먼저 넣은 봉 때문에 새 행이 거의 생기지
 * 않아, 행 기준으로는 매번 누락으로 보인다(SPEC-COLLECTOR-CATCHUP-002).
 */
// @MX:ANCHOR: [AUTO] 재시작 후 누락 배치 재실행 진입점
// @MX:REASON: SPEC-COLLECTOR-CATCHUP-001 — ApplicationReadyEvent 리스너; 8개 스케줄러 fan_in >= 3
@Slf4j
@Component
@EnableConfigurationProperties(CatchUpProperties.class)
@ConditionalOnProperty(name = "aaa.catchup.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@SuppressWarnings({
    "PMD.ExcessiveImports", // 8개 스케줄러 + 10개 리포지토리 + Java 유틸 imports — 불가피
    "PMD.CouplingBetweenObjects" // 8개 스케줄러 + 10개 리포지토리 의존 — catch-up 레지스트리 설계상 불가피
})
public class CatchUpRunner {

    /** lastLoad 변환 기준 zone — unit.zone과 무관하게 항상 KST 고정 (MA-02, AC-12). */
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /**
     * 국내 일봉 체인 단위의 일봉 신선도 집합 — 국내 종목 시장만 본다. 업종지수({@link Market#KRX}) 행은 17:05 배치가 당일 봉을 쓰므로 섞으면
     * 07:00 체인 실패를 가린다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-008, F8).
     */
    private static final List<Market> DOMESTIC_STOCK_MARKETS = List.of(Market.KOSPI, Market.KOSDAQ);

    /** 국내 체인 단위가 첫 캘린더 로드 시도를 기다리는 상한(REQ-AM2-008). 로드는 DB 조회 1회라 정상이면 즉시 끝난다. */
    static final Duration CALENDAR_LOAD_WAIT = Duration.ofSeconds(60);

    private final DomesticDailyOhlcvScheduler domesticDailyOhlcvScheduler;
    private final OverseasDailyOhlcvScheduler overseasDailyOhlcvScheduler;
    private final ShortSaleOverseasScheduler shortSaleOverseasScheduler;
    private final InvestOpinionScheduler investOpinionScheduler;
    private final FinancialRatioScheduler financialRatioScheduler;
    private final MacroExternalScheduler macroExternalScheduler;
    private final MarketBatchScheduler marketBatchScheduler;
    private final EtfRepresentativeScheduler etfRepresentativeScheduler;
    private final CreditBalanceScheduler creditBalanceScheduler;

    private final DailyOhlcvRepository dailyOhlcvRepository;
    private final InvestorTrendRepository investorTrendRepository;
    private final CreditBalanceRepository creditBalanceRepository;
    private final ShortSaleDomesticRepository shortSaleDomesticRepository;
    private final ShortSaleOverseasRepository shortSaleOverseasRepository;
    private final AnalystEstimateRepository analystEstimateRepository;
    private final FinancialRepository financialRepository;
    private final MacroIndicatorRepository macroIndicatorRepository;
    private final MarketIndicatorRepository marketIndicatorRepository;
    private final EtfRepresentativeHistoryRepository etfRepresentativeHistoryRepository;
    private final BatchLastLoadRepository batchLastLoadRepository;

    private final CatchUpProperties properties;
    private final Clock clock;
    private final ExpectedFireCalculator calculator;
    private final MarketOpenGate marketOpenGate;
    private final DomesticConfirmedWriteGuard confirmedWriteGuard;

    /**
     * 부팅 완료 이벤트 수신 후 별도 Virtual Thread에서 catch-up을 실행한다.
     *
     * <p>이벤트 콜백이 즉시 반환되어 readiness 비블로킹을 보장한다(AC-18).
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        Thread.ofVirtual().name("catch-up-runner").start(this::runCatchUp);
    }

    /**
     * catch-up 실행 — 단위를 순차 평가하고 stale 단위를 재실행한다.
     *
     * <p>캘린더가 필요 없는 단위를 먼저 평가하고, 캘린더를 기다리는 단위({@link CatchUpUnit#awaitsCalendar()})는 그 뒤에 평가한다 — 다른
     * 단위가 캘린더 대기에 묶이지 않게 한다(REQ-AM2-008).
     */
    void runCatchUp() {
        log.info("[catch-up] 누락 배치 점검 시작");
        List<CatchUpUnit> units = buildRegistry();
        Instant now = clock.instant();

        for (CatchUpUnit unit : units) {
            if (!unit.awaitsCalendar()) {
                processUnit(unit, now, true);
            }
        }
        for (CatchUpUnit unit : units) {
            if (unit.awaitsCalendar()) {
                boolean attemptFinished =
                        marketOpenGate.awaitFirstCalendarLoadAttempt(CALENDAR_LOAD_WAIT);
                processUnit(unit, clock.instant(), attemptFinished);
            }
        }
        log.info("[catch-up] 누락 배치 점검 완료");
    }

    /**
     * 단위 하나를 평가해 재실행 대상이면 실행한다. 예외는 단위 안에서 격리한다(AC-10).
     *
     * @param calendarReady 캘린더 대기 단위의 첫 로드 시도 종료 여부(대기하지 않는 단위는 항상 {@code true})
     */
    private void processUnit(CatchUpUnit unit, Instant now, boolean calendarReady) {
        try {
            CatchUpDecision decision = evaluate(unit, now);
            if (!decision.shouldRun()) {
                if (log.isDebugEnabled()) {
                    log.debug("[catch-up] batch={} 재실행 불필요 — {}", unit.name(), decision.reason());
                }
                return;
            }
            if (!calendarReady) {
                // REQ-AM2-008: 대기 시간 초과는 C(t) 계산 불가 건너뜀 — 완료 스탬프를 찍는 진입점을 부르지 않고 카운터로 드러낸다
                confirmedWriteGuard.recordUnavailableSkip(DomesticConfirmedWriteGuard.PATH_CHAIN);
                log.warn(
                        "[catch-up] batch={} 캘린더 첫 로드 시도가 {}초 안에 끝나지 않음 — 재실행 건너뜀",
                        unit.name(),
                        CALENDAR_LOAD_WAIT.toSeconds());
                return;
            }
            log.info("[catch-up] batch={} 누락 감지 → 즉시 재실행", unit.name());
            runWithTimeout(unit);
        } catch (Exception e) { // NOPMD.AvoidCatchingGenericException — per-unit 격리(AC-10)
            log.warn("[catch-up] batch={} 처리 중 예외 — 다음 단위로 계속", unit.name(), e);
        }
    }

    /**
     * 단위 판정 로직 (3단계: same-day / grace / stale).
     *
     * @param unit 평가 대상 단위
     * @param now 현재 시각
     * @return 판정 결과
     */
    CatchUpDecision evaluate(CatchUpUnit unit, Instant now) {
        // 1. expectedLastFire 계산
        Optional<Instant> maybeExpected = calculator.calculate(unit.cron(), unit.zone(), now);
        if (maybeExpected.isEmpty()) {
            return new CatchUpDecision(unit.name(), false, "슬롯 없음(8일 lookback 내 발화 없음)");
        }
        Instant expectedLastFire = maybeExpected.get();

        // 2. same-day 체크: expectedLastFire의 zone 기준 날짜 == now의 zone 기준 날짜
        ZoneId zone = ZoneId.of(unit.zone());
        LocalDate expectedDate = expectedLastFire.atZone(zone).toLocalDate();
        LocalDate nowDate = now.atZone(zone).toLocalDate();
        if (!expectedDate.equals(nowDate)) {
            return new CatchUpDecision(unit.name(), false, "same-day 조건 미충족(다른 날짜 슬롯)");
        }

        // 3. grace 체크: now > expectedLastFire + graceSeconds (strict >)
        Instant graceDeadline = expectedLastFire.plusSeconds(properties.graceSeconds());
        if (!now.isAfter(graceDeadline)) {
            return new CatchUpDecision(unit.name(), false, "grace 유예 중(아직 미경과)");
        }

        // 4. stale 체크
        boolean stale = isStale(unit, expectedLastFire);
        if (!stale) {
            return new CatchUpDecision(unit.name(), false, "이미 적재됨(stale 아님)");
        }

        return new CatchUpDecision(unit.name(), true, "누락 감지");
    }

    /**
     * lastLoad가 expectedLastFire보다 오래됐는지(stale) 판정한다.
     *
     * <p>chain 단위(domestic-daily-chain)는 suppliers 중 하나라도 stale이면 단위 stale. {@link
     * Optional#empty()} → stale (신규 테이블 시딩). lastLoad 변환은 항상 KST 고정(MA-02, AC-12).
     */
    private boolean isStale(CatchUpUnit unit, Instant expectedLastFire) {
        for (Supplier<Optional<LocalDateTime>> supplier : unit.lastLoadSuppliers()) {
            Optional<LocalDateTime> lastLoadOpt = supplier.get();
            if (lastLoadOpt.isEmpty()) {
                return true; // 신규 테이블 → stale
            }
            // lastLoad LocalDateTime → Instant (항상 KST 변환, MA-02)
            Instant lastLoadInstant = lastLoadOpt.get().atZone(KST).toInstant();

            if (unit.freshness() == Freshness.DATE) {
                // DATE 비교: 날짜만 비교 (KST 기준)
                LocalDate lastLoadDate = lastLoadInstant.atZone(KST).toLocalDate();
                LocalDate expectedDate = expectedLastFire.atZone(KST).toLocalDate();
                if (lastLoadDate.isBefore(expectedDate)) {
                    return true;
                }
            } else {
                // INSTANT 비교: lastLoad < expectedLastFire
                if (lastLoadInstant.isBefore(expectedLastFire)) {
                    return true;
                }
            }
        }
        return false;
    }

    // @MX:WARN: [AUTO] runWithTimeout — future.cancel(true)는 socket/HTTP I/O 블록 중단 불가능
    // @MX:REASON: [AUTO] KIS HTTP 수집 중 타임아웃 시 스레드가 I/O 반환까지 살아있을 수 있음(MI-B, §4.1).
    //             잔여 KIS 호출은 GuardedKisExecutor 직렬화로 동시 버스트 방지 — 수용된 트레이드오프.
    /**
     * 단위 배치를 타임아웃 내에 실행한다.
     *
     * <p>타임아웃 초과 시 인터럽트(베스트-에포트)하고 다음 단위로 진행한다(AC-18, §4.1 MI-B).
     *
     * <p><b>I/O 인터럽트 한계</b>: {@code future.cancel(true)}는 socket/HTTP 블록 중단을 보장하지 않는다. 타임아웃 후 잔여
     * KIS 호출이 백그라운드에서 완료될 수 있으나, {@code GuardedKisExecutor}가 직렬화하므로 다음 단위와 동시 버스트로 번지지 않는다.
     * package-private: 같은 패키지의 테스트에서 접근 가능.
     */
    @SuppressWarnings("PMD.CloseResource") // executor.shutdownNow() 호출로 finally에서 정리됨
    void runWithTimeout(CatchUpUnit unit) {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> future = executor.submit(() -> unit.trigger().run());
        try {
            future.get(properties.unitTimeoutSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("[catch-up] batch={} 타임아웃 — 다음 단위로 진행", unit.name());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[catch-up] batch={} 인터럽트", unit.name());
        } catch (ExecutionException e) {
            log.error("[catch-up] batch={} 재실행 중 예외", unit.name(), e.getCause());
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * catch-up 단위 레지스트리를 조립한다.
     *
     * <p>domestic-daily-chain: 3개 lastLoad supplier(일봉·투자자·공매도) — ANY-stale이면 단위 stale(AC-5). 일봉은
     * 국내 종목 시장(KOSPI·KOSDAQ)만 보고, 재실행은 첫 캘린더 로드 시도 뒤에 평가한다(SPEC-COLLECTOR-AFTERMKT-002
     * REQ-AM2-008). 신용잔고는 체인에서 분리된 독립 트리거이므로 별도 단위(domestic-credit-balance)로
     * 평가한다(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002).
     */
    List<CatchUpUnit> buildRegistry() {
        return List.of(
                new CatchUpUnit(
                        "domestic-daily-chain",
                        BatchCrons.DOMESTIC_DAILY_CHAIN_CRON,
                        BatchCrons.DOMESTIC_DAILY_CHAIN_ZONE,
                        Freshness.INSTANT,
                        List.of(
                                () ->
                                        dailyOhlcvRepository.findMaxCreatedAtByMarketsIn(
                                                DOMESTIC_STOCK_MARKETS),
                                investorTrendRepository::findMaxCreatedAt,
                                shortSaleDomesticRepository::findMaxCreatedAt),
                        domesticDailyOhlcvScheduler::collectDaily,
                        true),
                new CatchUpUnit(
                        "domestic-credit-balance",
                        BatchCrons.DOMESTIC_CREDIT_BALANCE_CRON,
                        BatchCrons.DOMESTIC_CREDIT_BALANCE_ZONE,
                        Freshness.INSTANT,
                        List.of(creditBalanceRepository::findMaxCreatedAt),
                        creditBalanceScheduler::collectCreditBalance),
                new CatchUpUnit(
                        OverseasDailyOhlcvScheduler.BATCH_LABEL,
                        BatchCrons.OVERSEAS_DAILY_CRON,
                        BatchCrons.OVERSEAS_DAILY_ZONE,
                        Freshness.INSTANT,
                        List.of(this::findOverseasDailyCompletedAt),
                        overseasDailyOhlcvScheduler::collectDaily),
                new CatchUpUnit(
                        "overseas-shortsale",
                        BatchCrons.OVERSEAS_SHORTSALE_CRON,
                        BatchCrons.OVERSEAS_SHORTSALE_ZONE,
                        Freshness.INSTANT,
                        List.of(shortSaleOverseasRepository::findMaxDailyCollectedAt),
                        shortSaleOverseasScheduler::collect),
                new CatchUpUnit(
                        "domestic-invest-opinion",
                        BatchCrons.DOMESTIC_INVEST_OPINION_CRON,
                        BatchCrons.DOMESTIC_INVEST_OPINION_ZONE,
                        Freshness.INSTANT,
                        List.of(analystEstimateRepository::findMaxCreatedAt),
                        investOpinionScheduler::collectInvestOpinion),
                new CatchUpUnit(
                        "domestic-financial-ratio",
                        BatchCrons.DOMESTIC_FINANCIAL_RATIO_CRON,
                        BatchCrons.DOMESTIC_FINANCIAL_RATIO_ZONE,
                        Freshness.INSTANT,
                        List.of(financialRepository::findMaxCreatedAt),
                        financialRatioScheduler::collectFinancialRatio),
                new CatchUpUnit(
                        "macro-external",
                        BatchCrons.MACRO_EXTERNAL_CRON,
                        BatchCrons.MACRO_EXTERNAL_ZONE,
                        Freshness.INSTANT,
                        List.of(macroIndicatorRepository::findMaxCreatedAt),
                        macroExternalScheduler::collectExternal),
                new CatchUpUnit(
                        "market-indicators",
                        BatchCrons.MARKET_INDICATORS_CRON,
                        BatchCrons.MARKET_INDICATORS_ZONE,
                        Freshness.INSTANT,
                        List.of(marketIndicatorRepository::findMaxCreatedAt),
                        marketBatchScheduler::collectMarket),
                new CatchUpUnit(
                        "domestic-etf-representative",
                        BatchCrons.DOMESTIC_ETF_REPRESENTATIVE_CRON,
                        BatchCrons.DOMESTIC_ETF_REPRESENTATIVE_ZONE,
                        Freshness.DATE,
                        List.of(etfRepresentativeHistoryRepository::findMaxEffectiveFrom),
                        etfRepresentativeScheduler::recalculateWeekly),
                // @MX:NOTE: [AUTO] USDKRW 전용 catch-up 유닛 — 지표코드 스코프 신선도(TASK-C4) 사용
                // @MX:REASON: [AUTO] SPEC-COLLECTOR-MARKETIND-004 TASK-C5, REQ-007/-008 —
                // USDKRW(10:30
                // KST)와 6종(17:05 KST)이 스케줄 분리된 상태에서 market-indicators 유닛의 비-스코프
                // findMaxCreatedAt()을 공유하면 한 배치의 성공이 다른 배치의 실패를 은폐한다.
                new CatchUpUnit(
                        "usdkrw-daily",
                        BatchCrons.USDKRW_DAILY_CRON,
                        BatchCrons.USDKRW_DAILY_ZONE,
                        Freshness.INSTANT,
                        List.of(
                                () ->
                                        marketIndicatorRepository.findMaxCreatedAtByIndicatorCode(
                                                IndicatorCode.USDKRW)),
                        marketBatchScheduler::collectUsdkrwDaily));
    }

    /**
     * 해외 일봉 배치가 마지막으로 끝까지 진행한 시각을 KST로 반환한다 (SPEC-COLLECTOR-CATCHUP-002 REQ-CDB-001~005).
     *
     * <p>종목별 성공 여부와 무관한 완료 시각이다. 저장소 조회가 실패하면 값이 없는 것과 같이 취급해 재실행하게 한다 — 예외를 그대로 두면 단위별 격리가 삼켜 실제로
     * 놓친 배치까지 건너뛴다. 중복 실행은 저장이 중복을 무시하므로 안전하다.
     */
    private Optional<LocalDateTime> findOverseasDailyCompletedAt() {
        try {
            return batchLastLoadRepository
                    .find(OverseasDailyOhlcvScheduler.BATCH_LABEL)
                    .map(completedAt -> LocalDateTime.ofInstant(completedAt, KST));
        } catch (DataAccessException e) {
            log.warn(
                    "[catch-up] batch={} 완료 시각 조회 실패 — 누락으로 보고 재실행",
                    OverseasDailyOhlcvScheduler.BATCH_LABEL,
                    e);
            return Optional.empty();
        }
    }
}
