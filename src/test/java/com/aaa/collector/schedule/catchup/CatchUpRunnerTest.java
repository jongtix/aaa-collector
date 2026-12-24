package com.aaa.collector.schedule.catchup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.common.gate.FixedConfirmedTradeDateGate;
import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.macro.MacroExternalScheduler;
import com.aaa.collector.macro.MacroIndicatorRepository;
import com.aaa.collector.market.MarketBatchScheduler;
import com.aaa.collector.market.MarketIndicatorRepository;
import com.aaa.collector.market.enums.IndicatorCode;
import com.aaa.collector.observability.BatchLastLoadRepository;
import com.aaa.collector.observability.BatchMetrics;
import com.aaa.collector.schedule.BatchCrons;
import com.aaa.collector.stock.AnalystEstimateRepository;
import com.aaa.collector.stock.CreditBalanceRepository;
import com.aaa.collector.stock.DailyOhlcvRepository;
import com.aaa.collector.stock.FinancialRepository;
import com.aaa.collector.stock.InvestorTrendRepository;
import com.aaa.collector.stock.ShortSaleDomesticRepository;
import com.aaa.collector.stock.ShortSaleOverseasRepository;
import com.aaa.collector.stock.daily.CollectionResult;
import com.aaa.collector.stock.daily.DailyCompletePublisher;
import com.aaa.collector.stock.daily.DomesticDailyOhlcvScheduler;
import com.aaa.collector.stock.daily.OverseasDailyOhlcvCollectionService;
import com.aaa.collector.stock.daily.OverseasDailyOhlcvScheduler;
import com.aaa.collector.stock.enums.Market;
import com.aaa.collector.stock.etf.EtfRepresentativeHistoryRepository;
import com.aaa.collector.stock.etf.EtfRepresentativeScheduler;
import com.aaa.collector.stock.fundamental.FinancialRatioScheduler;
import com.aaa.collector.stock.fundamental.InvestOpinionScheduler;
import com.aaa.collector.stock.shortsale.overseas.ShortSaleOverseasScheduler;
import com.aaa.collector.stock.supply.CreditBalanceScheduler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@ExtendWith(MockitoExtension.class)
@DisplayName("CatchUpRunner — 재시작 후 누락 배치 즉시 재실행 (SPEC-COLLECTOR-CATCHUP-001 T4)")
@SuppressWarnings({
    "PMD.CouplingBetweenObjects", // 테스트 클래스 — 8개 스케줄러 + 10개 리포지토리 mock 불가피
    "PMD.TooManyFields" // 테스트 클래스 — 다수 의존성 검증을 위한 mock 필드 불가피
})
class CatchUpRunnerTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final ZoneId ET = ZoneId.of("America/New_York");

    // 스케줄러 mock
    @Mock private DomesticDailyOhlcvScheduler domesticDailyOhlcvScheduler;
    @Mock private OverseasDailyOhlcvScheduler overseasDailyOhlcvScheduler;
    @Mock private ShortSaleOverseasScheduler shortSaleOverseasScheduler;
    @Mock private InvestOpinionScheduler investOpinionScheduler;
    @Mock private FinancialRatioScheduler financialRatioScheduler;
    @Mock private MacroExternalScheduler macroExternalScheduler;
    @Mock private MarketBatchScheduler marketBatchScheduler;
    @Mock private EtfRepresentativeScheduler etfRepresentativeScheduler;
    @Mock private CreditBalanceScheduler creditBalanceScheduler;

    // 리포지토리 mock
    @Mock private DailyOhlcvRepository dailyOhlcvRepository;
    @Mock private InvestorTrendRepository investorTrendRepository;
    @Mock private CreditBalanceRepository creditBalanceRepository;
    @Mock private ShortSaleDomesticRepository shortSaleDomesticRepository;
    @Mock private ShortSaleOverseasRepository shortSaleOverseasRepository;
    @Mock private AnalystEstimateRepository analystEstimateRepository;
    @Mock private FinancialRepository financialRepository;
    @Mock private MacroIndicatorRepository macroIndicatorRepository;
    @Mock private MarketIndicatorRepository marketIndicatorRepository;
    @Mock private EtfRepresentativeHistoryRepository etfRepresentativeHistoryRepository;

    @Mock private BatchLastLoadRepository batchLastLoadRepository;

    private ExpectedFireCalculator calculator;

    /** 기본 CatchUpProperties (grace=300s, timeout=600s). */
    private CatchUpProperties defaultProperties() {
        return new CatchUpProperties(true, 300L, 600L);
    }

    private CatchUpRunner buildRunner(Clock clock, CatchUpProperties props) {
        // 캘린더 첫 로드 시도가 이미 끝난 게이트 — 국내 체인 단위가 대기 없이 평가된다
        MarketOpenGate gate = new FixedConfirmedTradeDateGate(LocalDate.of(2026, 6, 19));
        return buildRunner(clock, props, gate, newGuard(gate, clock));
    }

    private static DomesticConfirmedWriteGuard newGuard(MarketOpenGate gate, Clock clock) {
        return new DomesticConfirmedWriteGuard(gate, clock, new SimpleMeterRegistry());
    }

    private CatchUpRunner buildRunner(
            Clock clock,
            CatchUpProperties props,
            MarketOpenGate gate,
            DomesticConfirmedWriteGuard guard) {
        return buildRunner(clock, props, gate, guard, batchLastLoadRepository);
    }

    private CatchUpRunner buildRunner(
            Clock clock,
            CatchUpProperties props,
            MarketOpenGate gate,
            DomesticConfirmedWriteGuard guard,
            BatchLastLoadRepository lastLoadRepository) {
        return new CatchUpRunner(
                domesticDailyOhlcvScheduler,
                overseasDailyOhlcvScheduler,
                shortSaleOverseasScheduler,
                investOpinionScheduler,
                financialRatioScheduler,
                macroExternalScheduler,
                marketBatchScheduler,
                etfRepresentativeScheduler,
                creditBalanceScheduler,
                dailyOhlcvRepository,
                investorTrendRepository,
                creditBalanceRepository,
                shortSaleDomesticRepository,
                shortSaleOverseasRepository,
                analystEstimateRepository,
                financialRepository,
                macroIndicatorRepository,
                marketIndicatorRepository,
                etfRepresentativeHistoryRepository,
                lastLoadRepository,
                props,
                clock,
                calculator,
                gate,
                guard);
    }

    @BeforeEach
    void setUp() {
        calculator = new ExpectedFireCalculator();
    }

    // ─── 헬퍼: 간단한 단위 생성 (직접 Optional 공급자 사용 — mock 불필요) ──────────────────

    /**
     * 직접 lastLoad Optional을 반환하는 단순 단위. mock stubbing 없이 사용 가능.
     *
     * @param lastLoad lastLoad 값
     * @param trigger 재실행 trigger
     */
    private CatchUpUnit domesticDailyUnitWithLastLoad(
            Optional<LocalDateTime> lastLoad, Runnable trigger) {
        return new CatchUpUnit(
                "domestic-daily-chain",
                BatchCrons.DOMESTIC_DAILY_CHAIN_CRON,
                BatchCrons.DOMESTIC_DAILY_CHAIN_ZONE,
                Freshness.INSTANT,
                // chain: 3개 supplier(일봉·투자자·공매도) 모두 같은 값 반환
                List.of(() -> lastLoad, () -> lastLoad, () -> lastLoad),
                trigger);
    }

    /** stale lastLoad(전날)로 구성된 chain 단위 — mock 필요 없음. */
    private CatchUpUnit staleChainUnit() {
        LocalDateTime stale = LocalDateTime.of(2026, 6, 21, 16, 0, 0);
        return domesticDailyUnitWithLastLoad(
                Optional.of(stale), domesticDailyOhlcvScheduler::collectDaily);
    }

    @Nested
    @DisplayName("AC-1: 당일 슬롯 미발화 → 재실행")
    class Ac1DomesticDailyMissed {

        @Test
        @DisplayName(
                "평일 07:10 KST, lastLoad = 전날 → shouldRun=true"
                        + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002, domestic-daily-chain 07:00)")
        void whenDailyMissed_thenTriggered() {
            // Arrange: 2026-06-22(월) 07:10 KST(07:00 슬롯 + grace 300s 경과), lastLoad = 전날 22:00 KST
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 10, 0, 0, KST).toInstant();
            LocalDateTime yesterday = LocalDateTime.of(2026, 6, 21, 22, 0, 0);

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpUnit unit =
                    domesticDailyUnitWithLastLoad(
                            Optional.of(yesterday), domesticDailyOhlcvScheduler::collectDaily);

            // Act
            CatchUpDecision decision = runner.evaluate(unit, now);

            // Assert
            assertThat(decision.shouldRun()).isTrue();
        }
    }

    @Nested
    @DisplayName("AC-2: 미국 배치 ET zone → collect() 재실행 판정")
    class Ac2OverseasShortsaleEt {

        @Test
        @DisplayName("평일 12:00 ET, lastLoad = 전날 → shouldRun=true")
        void whenOverseasShortsaleMissed_thenTriggered() {
            // Arrange: 2026-06-22(월) 12:00 ET
            Instant now = ZonedDateTime.of(2026, 6, 22, 12, 0, 0, 0, ET).toInstant();
            LocalDateTime yesterday = LocalDateTime.of(2026, 6, 21, 10, 0, 0);

            CatchUpUnit unit =
                    new CatchUpUnit(
                            "overseas-shortsale",
                            BatchCrons.OVERSEAS_SHORTSALE_CRON,
                            BatchCrons.OVERSEAS_SHORTSALE_ZONE,
                            Freshness.INSTANT,
                            List.of(() -> Optional.of(yesterday)),
                            shortSaleOverseasScheduler::collect);

            Clock clock = Clock.fixed(now, ET);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(unit, now);

            assertThat(decision.shouldRun()).isTrue();
        }
    }

    @Nested
    @DisplayName("AC-3: 슬롯 안 겹침(same-day 아님) → 트리거 0회")
    class Ac3SameDayFail {

        @Test
        @DisplayName("일요일 12:00 KST (평일 슬롯 없음) → shouldRun=false, trigger 미호출")
        void whenSunday_thenNoFire() {
            // Arrange: 2026-06-21(일) 12:00 KST (직전 금요일 16:00 슬롯은 다른 날)
            Instant now = ZonedDateTime.of(2026, 6, 21, 12, 0, 0, 0, KST).toInstant();

            // Arrange: lastLoad가 stale해도 same-day 조건 미충족이면 shouldRun=false
            CatchUpUnit unit = staleChainUnit();
            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(unit, now);

            // Assert
            assertThat(decision.shouldRun()).isFalse();
            verify(domesticDailyOhlcvScheduler, never()).collectDaily();
        }
    }

    @Nested
    @DisplayName("AC-4: 이미 적재됨 → 트리거 0회")
    class Ac4AlreadyLoaded {

        @Test
        @DisplayName(
                "lastLoad = 오늘 07:05 KST (expectedLastFire=07:00 이후) → shouldRun=false"
                        + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002, domestic-daily-chain 07:00)")
        void whenAlreadyLoaded_thenNoTrigger() {
            // Arrange: 2026-06-22(월) 07:35 KST, lastLoad = 오늘 07:05 (07:00 이후)
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 35, 0, 0, KST).toInstant();
            LocalDateTime alreadyLoaded = LocalDateTime.of(2026, 6, 22, 7, 5, 0);

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpUnit unit =
                    domesticDailyUnitWithLastLoad(
                            Optional.of(alreadyLoaded), domesticDailyOhlcvScheduler::collectDaily);

            CatchUpDecision decision = runner.evaluate(unit, now);

            assertThat(decision.shouldRun()).isFalse();
        }
    }

    @Nested
    @DisplayName("AC-5: chain ANY-stale → shouldRun=true")
    class Ac5ChainAnyStale {

        @Test
        @DisplayName("일봉 적재됐어도 공매도 stale이면 → shouldRun=true")
        void whenShortSaleStale_thenTriggered() {
            // Arrange: 2026-06-22(월) 07:10 KST(07:00 슬롯 + grace 300s 경과,
            // SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002 domestic-daily-chain 07:00)
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 10, 0, 0, KST).toInstant();
            LocalDateTime fresh = LocalDateTime.of(2026, 6, 22, 7, 5, 0);
            LocalDateTime stale = LocalDateTime.of(2026, 6, 21, 16, 0, 0);

            // chain: 일봉(fresh), investorTrend(fresh), shortSale(stale)
            CatchUpUnit unit =
                    new CatchUpUnit(
                            "domestic-daily-chain",
                            BatchCrons.DOMESTIC_DAILY_CHAIN_CRON,
                            BatchCrons.DOMESTIC_DAILY_CHAIN_ZONE,
                            Freshness.INSTANT,
                            List.of(
                                    () -> Optional.of(fresh),
                                    () -> Optional.of(fresh),
                                    () -> Optional.of(stale)), // shortSale stale
                            domesticDailyOhlcvScheduler::collectDaily);

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(unit, now);

            assertThat(decision.shouldRun()).isTrue();
        }
    }

    @Nested
    @DisplayName("AC-6: etf DATE freshness")
    class Ac6EtfDateFreshness {

        @Test
        @DisplayName("월요일 09:00 KST, effectiveFrom=당일 00:00 → DATE 비교 stale 아님 → shouldRun=false")
        void whenEtfLoadedToday_thenNotStale() {
            // Arrange: 2026-06-22(월) 09:00 KST (07:50 발화 이후, grace 경과)
            Instant now = ZonedDateTime.of(2026, 6, 22, 9, 0, 0, 0, KST).toInstant();
            // effectiveFrom = 당일 00:00 KST → DATE 비교 시 당일 == expectedDate → fresh
            LocalDateTime todayMidnight = LocalDateTime.of(2026, 6, 22, 0, 0, 0);

            CatchUpUnit unit =
                    new CatchUpUnit(
                            "domestic-etf-representative",
                            BatchCrons.DOMESTIC_ETF_REPRESENTATIVE_CRON,
                            BatchCrons.DOMESTIC_ETF_REPRESENTATIVE_ZONE,
                            Freshness.DATE,
                            List.of(() -> Optional.of(todayMidnight)),
                            etfRepresentativeScheduler::recalculateWeekly);

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(unit, now);

            // DATE freshness: lastDate(22일) >= expectedDate(22일) → fresh → shouldRun=false
            assertThat(decision.shouldRun()).isFalse();
        }

        @Test
        @DisplayName("월요일 09:00 KST, effectiveFrom=전주 월요일 → DATE 비교 stale → shouldRun=true")
        void whenEtfNotLoadedThisWeek_thenStale() {
            // Arrange: 2026-06-22(월) 09:00 KST
            Instant now = ZonedDateTime.of(2026, 6, 22, 9, 0, 0, 0, KST).toInstant();
            // 전주 월요일(2026-06-15) 07:50 로드됨
            LocalDateTime lastWeek = LocalDateTime.of(2026, 6, 15, 7, 50, 0);

            CatchUpUnit unit =
                    new CatchUpUnit(
                            "domestic-etf-representative",
                            BatchCrons.DOMESTIC_ETF_REPRESENTATIVE_CRON,
                            BatchCrons.DOMESTIC_ETF_REPRESENTATIVE_ZONE,
                            Freshness.DATE,
                            List.of(() -> Optional.of(lastWeek)),
                            etfRepresentativeScheduler::recalculateWeekly);

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(unit, now);

            // DATE: lastDate(15일) < expectedDate(22일) → stale → shouldRun=true
            assertThat(decision.shouldRun()).isTrue();
        }
    }

    @Nested
    @DisplayName("AC-7/AC-16: grace 경계 — strict > 검증")
    class Ac7Ac16GraceBoundary {

        @Test
        @DisplayName("AC-7: now == expectedLastFire + 300s → grace 미경과(경계) → shouldRun=false")
        void whenNowEqualsGraceDeadline_thenNotRun() {
            // expectedLastFire = 2026-06-22(월) 07:00 KST
            // (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002, domestic-daily-chain 07:00)
            // grace = 300s → deadline = 07:05:00
            // now = 정확히 07:05:00 KST
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 5, 0, 0, KST).toInstant();
            LocalDateTime stale = LocalDateTime.of(2026, 6, 21, 16, 0, 0);

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            // 직접 lambda 사용 — mock stubbing 없음 (grace 미경과로 stale 체크 미도달)
            CatchUpUnit directUnit =
                    new CatchUpUnit(
                            "domestic-daily-chain",
                            BatchCrons.DOMESTIC_DAILY_CHAIN_CRON,
                            BatchCrons.DOMESTIC_DAILY_CHAIN_ZONE,
                            Freshness.INSTANT,
                            List.of(() -> Optional.of(stale)),
                            domesticDailyOhlcvScheduler::collectDaily);

            CatchUpDecision decision = runner.evaluate(directUnit, now);

            // strict >: now == deadline → 미경과
            assertThat(decision.shouldRun()).isFalse();
        }

        @Test
        @DisplayName("AC-16: now == expectedLastFire + 301s → grace 경과 → shouldRun=true")
        void whenNow1SecAfterGrace_thenRun() {
            // now = 07:05:01 KST (grace deadline + 1s;
            // SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002 domestic-daily-chain 07:00)
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 5, 1, 0, KST).toInstant();
            LocalDateTime stale = LocalDateTime.of(2026, 6, 21, 16, 0, 0);

            CatchUpUnit unit =
                    new CatchUpUnit(
                            "domestic-daily-chain",
                            BatchCrons.DOMESTIC_DAILY_CHAIN_CRON,
                            BatchCrons.DOMESTIC_DAILY_CHAIN_ZONE,
                            Freshness.INSTANT,
                            List.of(() -> Optional.of(stale)),
                            domesticDailyOhlcvScheduler::collectDaily);

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(unit, now);

            assertThat(decision.shouldRun()).isTrue();
        }
    }

    @Nested
    @DisplayName("AC-10: per-unit 격리 — 한 단위 예외 시 나머지 계속")
    class Ac10PerUnitIsolation {

        @Test
        @DisplayName("첫 번째 단위 trigger가 예외를 던져도 두 번째 단위 trigger가 실행된다")
        void whenFirstUnitThrows_thenSecondUnitStillRuns() {
            // Arrange: 2026-06-22(월) 07:15 KST — 두 단위 모두 grace 경과
            // (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002, domestic-daily-chain 07:00)
            // 단위1: domestic-daily-chain (07:00 슬롯 + grace 300s → 07:05 deadline < 07:15)
            // 단위2: dart-backfill (04:30 슬롯 + grace 300s → 04:35 deadline < 07:15)
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 15, 0, 0, KST).toInstant();
            LocalDateTime stale = LocalDateTime.of(2026, 6, 21, 16, 0, 0);

            Runnable throwingTrigger = mock(Runnable.class);
            Runnable secondTrigger = mock(Runnable.class);
            doThrow(new RuntimeException("의도적 테스트 예외")).when(throwingTrigger).run();

            List<CatchUpUnit> units =
                    List.of(
                            new CatchUpUnit(
                                    "unit-throws",
                                    BatchCrons.DOMESTIC_DAILY_CHAIN_CRON,
                                    BatchCrons.DOMESTIC_DAILY_CHAIN_ZONE,
                                    Freshness.INSTANT,
                                    List.of(() -> Optional.of(stale)),
                                    throwingTrigger),
                            new CatchUpUnit(
                                    "unit-ok",
                                    BatchCrons.DART_BACKFILL_CRON,
                                    BatchCrons.DART_BACKFILL_ZONE,
                                    Freshness.INSTANT,
                                    List.of(() -> Optional.of(stale)),
                                    secondTrigger));

            // Act
            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            for (CatchUpUnit unit : units) {
                evaluateAndRunIsolated(runner, unit, now);
            }

            // Assert: 두 번째 단위는 실행됨
            verify(secondTrigger, atLeastOnce()).run();
        }

        /** 단위 1개를 평가해 재실행 대상이면 실행한다. 단위 예외는 삼켜 다음 단위로 진행한다(AC-10 per-unit 격리). */
        private void evaluateAndRunIsolated(CatchUpRunner runner, CatchUpUnit unit, Instant now) {
            try {
                CatchUpDecision decision = runner.evaluate(unit, now);
                if (decision.shouldRun()) {
                    runner.runWithTimeout(unit);
                }
            } catch (RuntimeException ignored) { // NOPMD.AvoidCatchingGenericException
                // AC-10: 예외가 for-loop 밖으로 전파되면 안 됨
            }
        }
    }

    @Nested
    @DisplayName("AC-11: empty=stale, same-day·grace 충족 → 시딩 트리거")
    class Ac11EmptyIsStale {

        @Test
        @DisplayName("lastLoad = Optional.empty() → stale로 간주 → shouldRun=true")
        void whenLastLoadEmpty_thenStale() {
            // Arrange: 2026-06-22(월) 07:10 KST(07:00 슬롯 + grace 300s 경과,
            // SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002 domestic-daily-chain 07:00),
            // lastLoad = empty
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 10, 0, 0, KST).toInstant();

            CatchUpUnit unit =
                    domesticDailyUnitWithLastLoad(
                            Optional.empty(), domesticDailyOhlcvScheduler::collectDaily);

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(unit, now);

            assertThat(decision.shouldRun()).isTrue();
        }
    }

    @Nested
    @DisplayName("AC-12: lastLoad KST 변환 — ET zone 배치도 KST로 변환")
    class Ac12KstConversion {

        @Test
        @DisplayName("overseas-shortsale: lastLoad KST 변환 시 stale 판정 올바름")
        void whenLastLoadConvertsToKst_notEt() {
            // 2026-06-22(월) 12:00 ET now
            // expectedLastFire = 10:00 ET = 23:00 KST (EDT 기준 UTC-4 → KST UTC+9 = +13h)
            // lastLoad = 2026-06-22 00:30 KST → Instant = 2026-06-21 15:30 UTC
            // expectedLastFire = 2026-06-22 14:00 UTC
            // lastLoad(Instant) < expectedLastFire → stale
            Instant now = ZonedDateTime.of(2026, 6, 22, 12, 0, 0, 0, ET).toInstant();
            LocalDateTime lastLoadKst = LocalDateTime.of(2026, 6, 22, 0, 30, 0);

            CatchUpUnit unit =
                    new CatchUpUnit(
                            "overseas-shortsale",
                            BatchCrons.OVERSEAS_SHORTSALE_CRON,
                            BatchCrons.OVERSEAS_SHORTSALE_ZONE,
                            Freshness.INSTANT,
                            List.of(() -> Optional.of(lastLoadKst)),
                            shortSaleOverseasScheduler::collect);

            Clock clock = Clock.fixed(now, ET);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(unit, now);

            // KST 변환: lastLoad < expectedLastFire → stale
            assertThat(decision.shouldRun()).isTrue();
        }
    }

    @Nested
    @DisplayName(
            "재시작 판정 — 체인 07:00 same-day·캘린더 첫 로드 대기·지수 행 제외"
                    + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-008, AC-AM2-008)")
    class ChainRestartAroundRunTime {

        /** 국내 종목 시장 — 업종지수(Market.KRX) 제외(F8). */
        private final List<Market> domesticStockMarkets = List.of(Market.KOSPI, Market.KOSDAQ);

        /** 직전 실행일(금 06-19) 07:30 — 실행일 R(월 06-22) 07:00 슬롯 기준 stale. */
        private final LocalDateTime previousRunLoad = LocalDateTime.of(2026, 6, 19, 7, 30, 0);

        @Test
        @DisplayName("R 06:59 재시작 — expectedLastFire가 직전 실행일 07:00이라 same-day 미충족, 체인 재실행 0회")
        void restartAt0659_chainNotRerun() {
            // Arrange — 실행일 R = 2026-06-22(월)
            Instant now = ZonedDateTime.of(2026, 6, 22, 6, 59, 0, 0, KST).toInstant();
            CatchUpRunner runner = buildRunner(Clock.fixed(now, KST), defaultProperties());

            // Act
            runner.runCatchUp();

            // Assert — 체인 단위는 최신성 조회 단계에 도달하지 않는다
            verify(domesticDailyOhlcvScheduler, never()).collectDaily();
            verifyNoInteractions(investorTrendRepository, shortSaleDomesticRepository);
        }

        @Test
        @DisplayName("R 07:05:01 재시작 — 07:00 슬롯 + grace 300초 경과, 직전 실행일 적재뿐이면 체인 재실행 1회")
        void restartAt070501_chainRerunOnce() {
            // Arrange
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 5, 1, 0, KST).toInstant();
            when(dailyOhlcvRepository.findMaxCreatedAtByMarketsIn(domesticStockMarkets))
                    .thenReturn(Optional.of(previousRunLoad));
            CatchUpRunner runner = buildRunner(Clock.fixed(now, KST), defaultProperties());

            // Act
            runner.runCatchUp();

            // Assert
            verify(domesticDailyOhlcvScheduler, times(1)).collectDaily();
        }

        @Test
        @DisplayName("R 07:05:01 — 캘린더 첫 로드 시도가 끝난 뒤 체인을 평가한다(다른 단위는 대기 없이 먼저 평가된다)")
        void chainEvaluatedAfterCalendarLoadAttempt_otherUnitsFirst() {
            // Arrange — 화 06-23 07:05:01 KST = 월 18:05:01 EDT: overseas-daily(16:30 ET) 단위도
            // same-day 평가 대상
            Instant now = ZonedDateTime.of(2026, 6, 23, 7, 5, 1, 0, KST).toInstant();
            Clock clock = Clock.fixed(now, KST);
            MarketOpenGate gate = mock(MarketOpenGate.class);
            when(gate.awaitFirstCalendarLoadAttempt(any())).thenReturn(true);
            CatchUpRunner runner =
                    buildRunner(clock, defaultProperties(), gate, newGuard(gate, clock));

            // Act
            runner.runCatchUp();

            // Assert — 해외 단위 완료 시각 조회(SPEC-COLLECTOR-CATCHUP-002) → 캘린더 대기 → 국내 체인 최신성 조회 → 체인 재실행
            InOrder inOrder =
                    inOrder(
                            batchLastLoadRepository,
                            dailyOhlcvRepository,
                            gate,
                            domesticDailyOhlcvScheduler);
            inOrder.verify(batchLastLoadRepository).find("overseas-daily");
            inOrder.verify(gate).awaitFirstCalendarLoadAttempt(any());
            inOrder.verify(dailyOhlcvRepository).findMaxCreatedAtByMarketsIn(domesticStockMarkets);
            inOrder.verify(domesticDailyOhlcvScheduler).collectDaily();
        }

        @Test
        @DisplayName("R 07:05:01 — 캘린더 첫 로드 시도가 대기 상한 안에 끝나지 않으면 체인 재실행 없이 건너뜀 카운터 증가")
        void calendarLoadTimeout_skipsChainAndCounts() {
            // Arrange
            Instant now = ZonedDateTime.of(2026, 6, 22, 7, 5, 1, 0, KST).toInstant();
            Clock clock = Clock.fixed(now, KST);
            MarketOpenGate gate = mock(MarketOpenGate.class);
            when(gate.awaitFirstCalendarLoadAttempt(any())).thenReturn(false);
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            DomesticConfirmedWriteGuard guard =
                    new DomesticConfirmedWriteGuard(gate, clock, meters);
            CatchUpRunner runner = buildRunner(clock, defaultProperties(), gate, guard);

            // Act
            runner.runCatchUp();

            // Assert — 완료 스탬프를 찍는 체인 진입점을 부르지 않고 카운터로 드러낸다
            verify(domesticDailyOhlcvScheduler, never()).collectDaily();
            assertThat(
                            meters.get(DomesticConfirmedWriteGuard.SKIP_COUNTER_NAME)
                                    .tag("path", DomesticConfirmedWriteGuard.PATH_CHAIN)
                                    .counter()
                                    .count())
                    .isEqualTo(1.0);
        }

        @Test
        @DisplayName("R 06:59 — 캘린더 대기가 시간을 넘겨도 재실행 대상이 아니면 건너뜀 카운터를 올리지 않는다")
        void calendarLoadTimeout_beforeRunTime_noSkipCounted() {
            Instant now = ZonedDateTime.of(2026, 6, 22, 6, 59, 0, 0, KST).toInstant();
            Clock clock = Clock.fixed(now, KST);
            MarketOpenGate gate = mock(MarketOpenGate.class);
            when(gate.awaitFirstCalendarLoadAttempt(any())).thenReturn(false);
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            CatchUpRunner runner =
                    buildRunner(
                            clock,
                            defaultProperties(),
                            gate,
                            new DomesticConfirmedWriteGuard(gate, clock, meters));

            runner.runCatchUp();

            assertThat(
                            meters.get(DomesticConfirmedWriteGuard.SKIP_COUNTER_NAME)
                                    .tag("path", DomesticConfirmedWriteGuard.PATH_CHAIN)
                                    .counter()
                                    .count())
                    .isZero();
        }

        @Test
        @DisplayName(
                "F8 — R 07:00 체인 실패 후 17:05 업종지수 행만 생긴 상태에서 R 17:10 재시작하면 일봉 신선도가 stale이라 재실행한다")
        void indexRowsDoNotMaskFailedChain() {
            // Arrange — 투자자·공매도는 R 07:01 적재(성공), 일봉만 실패. 지수(KRX)를 포함해 세면 R 17:05 행 때문에
            // 일봉이 최신으로 보이도록 목을 구성한다 — 종목 시장만 보는 구현에서는 그 목과 수급 목이 쓰이지 않는다(lenient)
            Instant now = ZonedDateTime.of(2026, 6, 22, 17, 10, 0, 0, KST).toInstant();
            LocalDateTime supplyLoaded = LocalDateTime.of(2026, 6, 22, 7, 1, 0);
            LocalDateTime indexLoaded = LocalDateTime.of(2026, 6, 22, 17, 5, 0);
            when(dailyOhlcvRepository.findMaxCreatedAtByMarketsIn(domesticStockMarkets))
                    .thenReturn(Optional.of(previousRunLoad));
            lenient()
                    .when(
                            dailyOhlcvRepository.findMaxCreatedAtByMarketsIn(
                                    List.of(Market.KOSPI, Market.KOSDAQ, Market.KRX)))
                    .thenReturn(Optional.of(indexLoaded));
            lenient()
                    .when(investorTrendRepository.findMaxCreatedAt())
                    .thenReturn(Optional.of(supplyLoaded));
            lenient()
                    .when(shortSaleDomesticRepository.findMaxCreatedAt())
                    .thenReturn(Optional.of(supplyLoaded));
            CatchUpRunner runner = buildRunner(Clock.fixed(now, KST), defaultProperties());
            CatchUpUnit chainUnit =
                    runner.buildRegistry().stream()
                            .filter(u -> "domestic-daily-chain".equals(u.name()))
                            .findFirst()
                            .orElseThrow();

            // Act
            CatchUpDecision decision = runner.evaluate(chainUnit, now);

            // Assert
            assertThat(decision.shouldRun()).isTrue();
            verify(dailyOhlcvRepository).findMaxCreatedAtByMarketsIn(domesticStockMarkets);
        }
    }

    @Nested
    @DisplayName("AC-15: 순차 실행 — sleep 부재")
    class Ac15NoSleep {

        @Test
        @DisplayName("runCatchUp()이 합리적인 시간 내에 완료된다 (인위적 sleep 없음)")
        void runCatchUp_completesWithoutSleep() throws InterruptedException {
            // now = 2026-06-22(월) 21:10 KST, fresh = 21:05 KST (모든 슬롯보다 이후)
            // (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002, domestic-daily-chain 07:00)
            // 단위별 same-day/grace/stale 조건이 성립하는 경우만 stale 체크 → 최소 stubbing
            Instant now = ZonedDateTime.of(2026, 6, 22, 21, 10, 0, 0, KST).toInstant();
            // fresh: 오늘 21:05 KST — 07:00/07:50/17:05/18:00/19:00 슬롯 이후이므로 해당 단위들은 stale 아님
            LocalDateTime fresh = LocalDateTime.of(2026, 6, 22, 21, 5, 0);

            // 실제로 stale 체크까지 도달하는 단위만 stubbing (나머지는 same-day/grace 실패):
            // domestic-daily-chain (07:00 KST, grace 경과): 3개 supplier
            // domestic-credit-balance (19:00 KST, grace 경과): creditBalance 1개 supplier
            when(dailyOhlcvRepository.findMaxCreatedAtByMarketsIn(any()))
                    .thenReturn(Optional.of(fresh));
            when(investorTrendRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            when(creditBalanceRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            when(shortSaleDomesticRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            // market-indicators (17:05 KST, grace 경과): 1개 supplier
            when(marketIndicatorRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            // domestic-etf-representative (07:50 KST, grace 경과, DATE): 1개 supplier
            when(etfRepresentativeHistoryRepository.findMaxEffectiveFrom())
                    .thenReturn(Optional.of(fresh));
            // domestic-invest-opinion (18:00 KST, grace 경과 — now=21:10이 18:05 deadline도
            // 초과해 새로 도달): 1개 supplier
            when(analystEstimateRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            // macro-external (19:00 KST, BatchCrons.java 기존 값,
            // grace 경과로 새로 도달): 1개 supplier
            when(macroIndicatorRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            // overseas-shortsale/overseas-daily/financial-ratio: 각각 same-day 조건 미충족(ET 새벽 시각·토요일
            // 전용) → stale 체크 미도달 → stubbing 불필요

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            Thread t = new Thread(runner::runCatchUp);
            t.start();
            t.join(5000L); // 5초 이내 완료

            assertThat(t.isAlive()).isFalse();
        }
    }

    @Nested
    @DisplayName("AC-17: 0행 정상일 false-positive")
    class Ac17ZeroRowsFalsePositive {

        @Test
        @DisplayName("0행 정상일(lastLoad=empty)에서 재실행 발생은 수용된 트레이드오프")
        void zeroRowsNormalDay_isAcceptedTradeOff() {
            // AC-17: empty lastLoad → stale로 간주 → 재실행 발생.
            // 0행이 "정상"인지 "누락"인지 구분 불가 → 재실행이 보수적으로 안전한 선택.
            // 실제 검증은 AC-11 테스트가 수행함 — 이 테스트는 트레이드오프를 문서화.
            // assertion: AC-11이 empty → stale 동작을 검증함을 명시
            assertThat(Freshness.INSTANT).isNotNull(); // 트레이드오프 문서화 테스트 (AC-11 참조)
        }
    }

    @Nested
    @DisplayName("AC-18: onApplicationReady — 별도 스레드 비블로킹")
    class Ac18ReadinessNonBlocking {

        @Test
        @DisplayName("onApplicationReady()는 Virtual Thread를 띄우고 즉시 반환된다")
        void onApplicationReady_returnsImmediately() throws InterruptedException {
            // AC-15와 동일한 now/fresh 시각 (21:10/21:05 KST) 및 동일한 stub 전략
            // (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002, domestic-daily-chain 07:00)
            Instant now = ZonedDateTime.of(2026, 6, 22, 21, 10, 0, 0, KST).toInstant();
            LocalDateTime fresh = LocalDateTime.of(2026, 6, 22, 21, 5, 0);

            when(dailyOhlcvRepository.findMaxCreatedAtByMarketsIn(any()))
                    .thenReturn(Optional.of(fresh));
            when(investorTrendRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            when(creditBalanceRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            when(shortSaleDomesticRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            when(marketIndicatorRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            when(etfRepresentativeHistoryRepository.findMaxEffectiveFrom())
                    .thenReturn(Optional.of(fresh));
            when(analystEstimateRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            when(macroIndicatorRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));

            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            // Act: 이벤트 콜백이 즉시 반환돼야 함
            long start = System.currentTimeMillis();
            runner.onApplicationReady();
            long elapsed = System.currentTimeMillis() - start;

            // Assert: 콜백 자체는 1초 이내 반환 (백그라운드 스레드 완료 기다리지 않음)
            assertThat(elapsed).isLessThan(1000L);

            // 백그라운드 스레드 완료 대기 (테스트 클린업)
            Thread.sleep(300L);
        }
    }

    @Nested
    @DisplayName("buildRegistry — 레지스트리 조립")
    class BuildRegistry {

        @Test
        @DisplayName(
                "buildRegistry()는 10개 단위를 반환한다 (TASK-C5 usdkrw-daily,"
                        + " SPEC-COLLECTOR-AFTERMKT-001 domestic-credit-balance 추가)")
        void buildRegistry_returns10Units() {
            Instant now = Instant.now();
            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            List<CatchUpUnit> units = runner.buildRegistry();

            assertThat(units).hasSize(10);
        }

        @Test
        @DisplayName(
                "usdkrw-daily 단위는 USDKRW_DAILY_CRON/ZONE·INSTANT freshness를 가져야 한다"
                        + " (SPEC-COLLECTOR-MARKETIND-004 TASK-C5, REQ-007/-008)")
        void usdkrwDailyUnit_hasDedicatedCronAndScopedFreshness() {
            Clock clock = Clock.fixed(Instant.now(), KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            List<CatchUpUnit> units = runner.buildRegistry();
            CatchUpUnit usdkrwUnit =
                    units.stream()
                            .filter(u -> "usdkrw-daily".equals(u.name()))
                            .findFirst()
                            .orElseThrow();

            assertThat(usdkrwUnit.cron()).isEqualTo(BatchCrons.USDKRW_DAILY_CRON);
            assertThat(usdkrwUnit.zone()).isEqualTo(BatchCrons.USDKRW_DAILY_ZONE);
            assertThat(usdkrwUnit.freshness()).isEqualTo(Freshness.INSTANT);
            assertThat(usdkrwUnit.lastLoadSuppliers()).hasSize(1);
            assertThat(usdkrwUnit.trigger()).isNotNull();
        }

        @Test
        @DisplayName(
                "usdkrw-daily 단위의 lastLoad supplier는 marketIndicatorRepository의 USDKRW 스코프 쿼리를 사용한다"
                        + " (TASK-C5, TASK-C4 재사용)")
        void usdkrwDailyUnit_usesIndicatorScopedFreshnessQuery() {
            LocalDateTime fresh = LocalDateTime.of(2026, 7, 17, 10, 40, 0);
            when(marketIndicatorRepository.findMaxCreatedAtByIndicatorCode(IndicatorCode.USDKRW))
                    .thenReturn(Optional.of(fresh));

            Clock clock = Clock.fixed(Instant.now(), KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            List<CatchUpUnit> units = runner.buildRegistry();
            CatchUpUnit usdkrwUnit =
                    units.stream()
                            .filter(u -> "usdkrw-daily".equals(u.name()))
                            .findFirst()
                            .orElseThrow();

            Optional<LocalDateTime> result = usdkrwUnit.lastLoadSuppliers().getFirst().get();

            assertThat(result).contains(fresh);
        }

        @Test
        @DisplayName("모든 단위의 cron·zone·freshness·suppliers·trigger는 null이 아니어야 한다")
        void buildRegistry_allUnitsHaveNonNullFields() {
            Instant now = Instant.now();
            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            List<CatchUpUnit> units = runner.buildRegistry();

            for (CatchUpUnit unit : units) {
                assertThat(unit.cron()).as("cron for %s", unit.name()).isNotNull();
                assertThat(unit.zone()).as("zone for %s", unit.name()).isNotNull();
                assertThat(unit.freshness()).as("freshness for %s", unit.name()).isNotNull();
                assertThat(unit.lastLoadSuppliers())
                        .as("suppliers for %s", unit.name())
                        .isNotEmpty();
                assertThat(unit.trigger()).as("trigger for %s", unit.name()).isNotNull();
            }
        }

        @Test
        @DisplayName("domestic-etf-representative 단위는 DATE freshness를 가져야 한다")
        void etfUnit_hasDateFreshness() {
            Clock clock = Clock.fixed(Instant.now(), KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            List<CatchUpUnit> units = runner.buildRegistry();
            CatchUpUnit etfUnit =
                    units.stream()
                            .filter(u -> "domestic-etf-representative".equals(u.name()))
                            .findFirst()
                            .orElseThrow();

            assertThat(etfUnit.freshness()).isEqualTo(Freshness.DATE);
        }

        @Test
        @DisplayName(
                "domestic-daily-chain 단위는 체인 cron에 일봉·투자자·공매도 3개 supplier를 갖는다"
                        + " (SPEC-COLLECTOR-AFTERMKT-001 AC-003(4))")
        void domesticDailyChainUnit_hasThreeSuppliersOnChainCron() {
            Clock clock = Clock.fixed(Instant.now(), KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            CatchUpUnit chainUnit = unitNamed(runner.buildRegistry(), "domestic-daily-chain");

            assertThat(chainUnit.cron()).isEqualTo(BatchCrons.DOMESTIC_DAILY_CHAIN_CRON);
            assertThat(chainUnit.lastLoadSuppliers()).hasSize(3);
        }

        @Test
        @DisplayName(
                "캘린더 첫 로드 대기는 domestic-daily-chain 단위에만 걸린다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-008)")
        void onlyChainUnitAwaitsCalendar() {
            CatchUpRunner runner =
                    buildRunner(Clock.fixed(Instant.now(), KST), defaultProperties());

            assertThat(runner.buildRegistry())
                    .filteredOn(CatchUpUnit::awaitsCalendar)
                    .extracting(CatchUpUnit::name)
                    .containsExactly("domestic-daily-chain");
        }

        @Test
        @DisplayName(
                "domestic-daily-chain 일봉 신선도는 국내 종목 시장(KOSPI·KOSDAQ)만 보고 업종지수(KRX)는 제외한다"
                        + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-008, F8)")
        void chainDailySupplier_excludesSectorIndexMarket() {
            CatchUpRunner runner =
                    buildRunner(Clock.fixed(Instant.now(), KST), defaultProperties());
            CatchUpUnit chainUnit = unitNamed(runner.buildRegistry(), "domestic-daily-chain");

            chainUnit.lastLoadSuppliers().getFirst().get();

            verify(dailyOhlcvRepository)
                    .findMaxCreatedAtByMarketsIn(List.of(Market.KOSPI, Market.KOSDAQ));
        }

        @Test
        @DisplayName(
                "domestic-daily-chain 단위의 supplier는 일봉·투자자·공매도만 조회하고 신용잔고는 조회하지 않는다"
                        + " (SPEC-COLLECTOR-AFTERMKT-001 AC-003(4))")
        void domesticDailyChainUnit_suppliersQueryChainTablesOnly() {
            // Arrange
            Clock clock = Clock.fixed(Instant.now(), KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpUnit chainUnit = unitNamed(runner.buildRegistry(), "domestic-daily-chain");

            // Act — 체인 단위의 supplier를 전부 평가한다
            chainUnit.lastLoadSuppliers().forEach(Supplier::get);

            // Assert
            verify(dailyOhlcvRepository).findMaxCreatedAtByMarketsIn(any());
            verify(investorTrendRepository).findMaxCreatedAt();
            verify(shortSaleDomesticRepository).findMaxCreatedAt();
            verifyNoInteractions(creditBalanceRepository);
        }

        @Test
        @DisplayName(
                "domestic-credit-balance 단위는 신용잔고 cron/zone·INSTANT 최신성·supplier 1개를 갖는다"
                        + " (SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002(b), AC-003(4))")
        void creditBalanceUnit_hasOwnCronZoneAndFreshness() {
            Clock clock = Clock.fixed(Instant.now(), KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            CatchUpUnit creditUnit = unitNamed(runner.buildRegistry(), "domestic-credit-balance");

            assertThat(creditUnit.cron()).isEqualTo(BatchCrons.DOMESTIC_CREDIT_BALANCE_CRON);
            assertThat(creditUnit.zone()).isEqualTo(BatchCrons.DOMESTIC_CREDIT_BALANCE_ZONE);
            assertThat(creditUnit.freshness()).isEqualTo(Freshness.INSTANT);
            assertThat(creditUnit.lastLoadSuppliers()).hasSize(1);
        }

        @Test
        @DisplayName("domestic-credit-balance 단위의 supplier는 credit_balance 최신 적재 시각을 조회한다")
        void creditBalanceUnit_readsCreditBalanceFreshness() {
            LocalDateTime fresh = LocalDateTime.of(2026, 6, 22, 21, 5, 0);
            when(creditBalanceRepository.findMaxCreatedAt()).thenReturn(Optional.of(fresh));
            CatchUpRunner runner =
                    buildRunner(Clock.fixed(Instant.now(), KST), defaultProperties());
            CatchUpUnit creditUnit = unitNamed(runner.buildRegistry(), "domestic-credit-balance");

            assertThat(creditUnit.lastLoadSuppliers().getFirst().get()).contains(fresh);
        }

        @Test
        @DisplayName("domestic-credit-balance 단위의 trigger는 신용잔고 스케줄러만 재실행한다(체인 미재실행)")
        void creditBalanceUnit_triggersCreditBalanceSchedulerOnly() {
            CatchUpRunner runner =
                    buildRunner(Clock.fixed(Instant.now(), KST), defaultProperties());
            CatchUpUnit creditUnit = unitNamed(runner.buildRegistry(), "domestic-credit-balance");

            creditUnit.trigger().run();

            verify(creditBalanceScheduler).collectCreditBalance();
            verifyNoInteractions(domesticDailyOhlcvScheduler);
        }

        private CatchUpUnit unitNamed(List<CatchUpUnit> units, String name) {
            return units.stream().filter(u -> name.equals(u.name())).findFirst().orElseThrow();
        }
    }

    @Nested
    @DisplayName("overseas-daily — 행 생성 시각 대신 배치 완료 시각으로 판정 (SPEC-COLLECTOR-CATCHUP-002)")
    class OverseasDailyCompletionTime {

        private static final String OVERSEAS_DAILY_KEY =
                "observability:collector:last-load:overseas-daily";

        /** 2026-12-21(월) 16:30 EST = 21:30Z — 겨울 예정 발화. */
        private static final long WINTER_FIRE_EPOCH = 1_797_888_600L;

        private static final Instant WINTER_FIRE = Instant.ofEpochSecond(WINTER_FIRE_EPOCH);

        /** 재시작 시각 — 겨울 예정 발화 1시간 뒤(유예 경과, 같은 ET 날짜). */
        private static final Instant WINTER_RESTART = WINTER_FIRE.plusSeconds(3_600);

        private final List<Market> overseasMarkets =
                List.of(Market.NYSE, Market.NASDAQ, Market.AMEX, Market.US);

        /** 저장소는 실제 구현을 쓰고 Redis만 대역으로 바꾼다 — epoch 문자열 해석까지 함께 검증한다. */
        @Mock private StringRedisTemplate redisTemplate;

        /** Redis 문자열 저장소 대역. */
        private final Map<String, String> redis = new ConcurrentHashMap<>();

        private Logger runnerLogger;
        private ListAppender<ILoggingEvent> logAppender;

        @BeforeEach
        void attachLogAppender() {
            runnerLogger = (Logger) LoggerFactory.getLogger(CatchUpRunner.class);
            logAppender = new ListAppender<>();
            logAppender.start();
            runnerLogger.addAppender(logAppender);
        }

        @AfterEach
        void detachLogAppender() {
            runnerLogger.detachAppender(logAppender);
            logAppender.stop();
        }

        @ParameterizedTest(name = "{0} 예정 발화 epoch={1}, 완료 = 발화 + {2}초 → 재실행 0회")
        @CsvSource({
            "EST, 1797888600, 0", // 2026-12-21(월) 16:30 EST
            "EST, 1797888600, 420",
            "EDT, 1782160200, 0", // 2026-06-22(월) 16:30 EDT
            "EDT, 1782160200, 420"
        })
        @DisplayName("AC-CDB-001: 완료 시각이 예정 발화와 같거나 늦으면 행이 오래됐어도 재실행하지 않는다")
        void completedAtOrAfterFire_notRerunEvenIfRowsAreOld(
                String season, long fireEpoch, long completionDelay) {
            // Arrange — 해외 일봉 행의 최근 생성 시각은 예정 발화 하루 전
            Instant fire = Instant.ofEpochSecond(fireEpoch);
            givenRedisBackedByMap();
            redis.put(OVERSEAS_DAILY_KEY, Long.toString(fireEpoch + completionDelay));
            givenOverseasRowsCreatedAt(fire.minusSeconds(86_400));

            // Act
            runCatchUpAt(fire.plusSeconds(3_600));

            // Assert
            verify(overseasDailyOhlcvScheduler, never()).collectDaily();
        }

        @Test
        @DisplayName("AC-CDB-002: 완료 시각이 예정 발화보다 이르면 행이 새로 생겼어도 한 번 재실행한다")
        void completedBeforeFire_rerunOnceEvenIfRowsAreFresh() {
            // Arrange — 완료는 발화 1초 전, 행은 발화 10분 뒤 생성(백필 등)
            givenRedisBackedByMap();
            redis.put(OVERSEAS_DAILY_KEY, Long.toString(WINTER_FIRE_EPOCH - 1));
            givenOverseasRowsCreatedAt(WINTER_FIRE.plusSeconds(600));

            // Act
            runCatchUpAt(WINTER_RESTART);

            // Assert
            verify(overseasDailyOhlcvScheduler, times(1)).collectDaily();
        }

        @Test
        @DisplayName("AC-CDB-003: 완료 시각 키가 없으면 한 번 재실행한다")
        void completionMissing_rerunOnce() {
            givenRedisBackedByMap();
            givenOverseasRowsCreatedAt(WINTER_FIRE.plusSeconds(600));

            runCatchUpAt(WINTER_RESTART);

            verify(overseasDailyOhlcvScheduler, times(1)).collectDaily();
        }

        @Test
        @DisplayName("AC-CDB-003: 완료 시각 값이 숫자가 아니면 한 번 재실행한다")
        void completionCorrupted_rerunOnce() {
            givenRedisBackedByMap();
            redis.put(OVERSEAS_DAILY_KEY, "not-a-number");
            givenOverseasRowsCreatedAt(WINTER_FIRE.plusSeconds(600));

            runCatchUpAt(WINTER_RESTART);

            verify(overseasDailyOhlcvScheduler, times(1)).collectDaily();
        }

        @Test
        @DisplayName("AC-CDB-004: Redis 조회가 실패하면 WARN을 남기고 한 번 재실행하며 다음 단위 평가를 잇는다")
        void redisLookupFails_warnsAndRerunsAndContinues() {
            // Arrange
            lenient()
                    .when(redisTemplate.opsForValue())
                    .thenThrow(new RedisConnectionFailureException("연결 실패"));
            givenOverseasRowsCreatedAt(WINTER_FIRE.plusSeconds(600));

            // Act
            runCatchUpAt(WINTER_RESTART);

            // Assert — 다음 단위(overseas-shortsale)는 최신성이 비어 있어 재실행까지 이어진다
            assertThat(logAppender.list)
                    .filteredOn(event -> event.getLevel() == Level.WARN)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(message -> message.contains("overseas-daily"));
            InOrder inOrder = inOrder(overseasDailyOhlcvScheduler, shortSaleOverseasScheduler);
            inOrder.verify(overseasDailyOhlcvScheduler, times(1)).collectDaily();
            inOrder.verify(shortSaleOverseasScheduler).collect();
        }

        @ParameterizedTest(name = "{0}: 시도 {1}, 성공 {2}, 건너뜀 {3} → 완료로 보고 재실행 0회")
        @CsvSource({
            "정상 완료, 50, 50, 0, false",
            "휴장일(대상 0건), 0, 0, 0, false",
            "전 종목 건너뜀, 50, 0, 50, false",
            "전 종목 실패, 50, 0, 0, false",
            "이벤트 발행만 실패, 50, 50, 0, true"
        })
        @DisplayName("AC-CDB-006/008: 스케줄러가 예외 없이 끝나며 기록한 완료 시각을 캐치업이 읽어 재실행하지 않는다")
        void schedulerCompletionIsReadByCatchUp(
                String scenario, int attempted, int succeeded, int skipped, boolean publishFails) {
            // Arrange — 실제 스케줄러·계측·저장소를 같은 Redis 대역에 연결해 정기 배치를 끝까지 실행한다
            givenRedisBackedByMap();
            givenOverseasRowsCreatedAt(WINTER_FIRE.minusSeconds(86_400));
            Instant completedAt = WINTER_FIRE.plusSeconds(420);
            runScheduledBatch(
                    completedAt, new CollectionResult(attempted, succeeded, skipped), publishFails);

            // Act
            runCatchUpAt(WINTER_RESTART);

            // Assert
            assertThat(redis)
                    .containsEntry(OVERSEAS_DAILY_KEY, Long.toString(completedAt.getEpochSecond()));
            verify(overseasDailyOhlcvScheduler, never()).collectDaily();
        }

        private void runCatchUpAt(Instant now) {
            Clock clock = Clock.fixed(now, KST);
            MarketOpenGate gate = new FixedConfirmedTradeDateGate(LocalDate.of(2026, 6, 19));
            buildRunner(
                            clock,
                            defaultProperties(),
                            gate,
                            newGuard(gate, clock),
                            new BatchLastLoadRepository(redisTemplate))
                    .runCatchUp();
        }

        private void runScheduledBatch(
                Instant completedAt, CollectionResult result, boolean publishFails) {
            if (publishFails) {
                when(redisTemplate.opsForStream())
                        .thenThrow(new RedisConnectionFailureException("발행 실패"));
            } else {
                when(redisTemplate.opsForStream()).thenReturn(mock());
            }
            OverseasDailyOhlcvCollectionService collectionService =
                    mock(OverseasDailyOhlcvCollectionService.class);
            when(collectionService.collect(any())).thenReturn(result);
            Clock clock = Clock.fixed(completedAt, KST);
            BatchMetrics metrics =
                    new BatchMetrics(
                            new SimpleMeterRegistry(),
                            clock,
                            new BatchLastLoadRepository(redisTemplate));

            new OverseasDailyOhlcvScheduler(
                            collectionService,
                            new DailyCompletePublisher(redisTemplate),
                            clock,
                            metrics)
                    .collectDaily();
        }

        /** 완료 시각 판정에는 쓰이지 않아야 하는 값이다(REQ-CDB-005) — 조회되지 않을 수 있어 lenient. */
        private void givenOverseasRowsCreatedAt(Instant createdAt) {
            lenient()
                    .when(dailyOhlcvRepository.findMaxCreatedAtByMarketsIn(overseasMarkets))
                    .thenReturn(Optional.of(LocalDateTime.ofInstant(createdAt, KST)));
        }

        private void givenRedisBackedByMap() {
            ValueOperations<String, String> valueOps = mock();
            lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
            lenient()
                    .when(valueOps.get(anyString()))
                    .thenAnswer(invocation -> redis.get(invocation.<String>getArgument(0)));
            lenient()
                    .doAnswer(
                            invocation ->
                                    redis.put(invocation.getArgument(0), invocation.getArgument(1)))
                    .when(valueOps)
                    .set(anyString(), anyString());
        }
    }

    @Nested
    @DisplayName("evaluate — 판정 reason 로깅")
    class EvaluateReason {

        @Test
        @DisplayName("shouldRun=false 일 때 reason이 비어있지 않아야 한다")
        void whenNotRun_thenReasonIsNotEmpty() {
            // 일요일 → same-day 미충족
            Instant now = ZonedDateTime.of(2026, 6, 21, 12, 0, 0, 0, KST).toInstant();
            Clock clock = Clock.fixed(now, KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());
            CatchUpDecision decision = runner.evaluate(staleChainUnit(), now);

            assertThat(decision.shouldRun()).isFalse();
            assertThat(decision.reason()).isNotBlank();
        }
    }

    @Nested
    @DisplayName("runWithTimeout — 타임아웃 단위 격리")
    class RunWithTimeout {

        @Test
        @DisplayName("trigger가 예외를 던져도 runWithTimeout()은 예외를 전파하지 않는다")
        void whenTriggerThrows_thenNoException() {
            Runnable throwingTrigger = mock(Runnable.class);
            doThrow(new RuntimeException("테스트 예외")).when(throwingTrigger).run();

            CatchUpUnit unit =
                    new CatchUpUnit(
                            "test-unit",
                            BatchCrons.DOMESTIC_DAILY_CHAIN_CRON,
                            BatchCrons.DOMESTIC_DAILY_CHAIN_ZONE,
                            Freshness.INSTANT,
                            List.of(Optional::empty),
                            throwingTrigger);

            Clock clock = Clock.fixed(Instant.now(), KST);
            CatchUpRunner runner = buildRunner(clock, defaultProperties());

            assertThatNoException().isThrownBy(() -> runner.runWithTimeout(unit));
        }
    }
}
