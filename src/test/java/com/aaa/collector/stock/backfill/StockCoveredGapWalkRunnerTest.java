package com.aaa.collector.stock.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aaa.collector.backfill.BackfillStatus;
import com.aaa.collector.backfill.BackfillStatusRepository;
import com.aaa.collector.backfill.BackfillStatusType;
import com.aaa.collector.backfill.CoveredCalendarDomain;
import com.aaa.collector.backfill.CoveredRangeService;
import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.common.gate.FixedConfirmedTradeDateGate;
import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.kis.gate.KeyLeaseRegistry.LeaseSession;
import com.aaa.collector.kis.websocket.KisMarketSchedule;
import com.aaa.collector.market.calendar.MarketCalendarRepository;
import com.aaa.collector.market.session.MarketSessionGate;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.daily.DomesticDailyOhlcvCollectionService;
import com.aaa.collector.stock.daily.OverseasDailyOhlcvCollectionService;
import com.aaa.collector.stock.enums.AssetType;
import com.aaa.collector.stock.enums.Market;
import com.aaa.collector.stock.supply.CreditBalanceCollectionService;
import com.aaa.collector.stock.supply.InvestorTrendCollectionService;
import com.aaa.collector.stock.supply.ShortSaleCollectionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * {@link StockCoveredGapWalkRunner} 단위 테스트 (aaa-infra#112, SPEC-COLLECTOR-BACKFILL-012 TASK-001).
 *
 * <p>매일 02:00 KST 백필 크론 발화 시점에는 미국(NYSE/NASDAQ/AMEX) 장이 아직 전일(ET) 거래 중이라, KST 벽시계 {@code today}를
 * 그대로 상한으로 주입하면 KIS가 미확정(장중) 부분바를 반환하고 {@code INSERT IGNORE}로 영구 저장되어 확정바 업데이트가 영구 차단된다. 이 테스트는
 * 진입점({@link StockCoveredGapWalkRunner#resolveCap(Stock, String)})에서 해외 종목은 ET 전일, 국내 {@code
 * credit_balance}는 KST 당일, 국내 {@code daily_ohlcv}·{@code investor_trend}·{@code
 * short_sale_domestic}은 확정 거래일 상한 C(t)를 상한으로 산출함을 검증한다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("StockCoveredGapWalkRunner — 해외/국내 상한 캡 (aaa-infra#112)")
class StockCoveredGapWalkRunnerTest {

    /**
     * 기존 테스트 시각(2026-07-21 02:00 KST, 화)의 실제 C(t) — 화 02:00은 월 07:00 실행 전이라 R*=월 07-20, C=금 07-17.
     */
    private static final LocalDate CONFIRMED = LocalDate.of(2026, 7, 17);

    @Mock private BackfillStatusRepository backfillStatusRepository;
    @Mock private CoveredRangeService coveredRangeService;
    @Mock private DomesticDailyOhlcvCollectionService domesticOhlcvService;
    @Mock private OverseasDailyOhlcvCollectionService overseasOhlcvService;
    @Mock private InvestorTrendCollectionService investorTrendService;
    @Mock private CreditBalanceCollectionService creditBalanceService;
    @Mock private ShortSaleCollectionService shortSaleService;

    private LeaseSession session;

    @BeforeEach
    void setUp() {
        session = mock(LeaseSession.class);
    }

    private StockCoveredGapWalkRunner runner(Clock clock) {
        return runner(clock, new FixedConfirmedTradeDateGate(CONFIRMED));
    }

    private StockCoveredGapWalkRunner runner(Clock clock, MarketOpenGate gate) {
        return new StockCoveredGapWalkRunner(
                backfillStatusRepository,
                coveredRangeService,
                domesticOhlcvService,
                overseasOhlcvService,
                investorTrendService,
                creditBalanceService,
                shortSaleService,
                clock,
                new DomesticConfirmedWriteGuard(gate, clock, new SimpleMeterRegistry()));
    }

    private Stock buildStock(String symbol, Market market) {
        return Stock.builder()
                .symbol(symbol)
                .market(market)
                .assetType(AssetType.STOCK)
                .active(true)
                .build();
    }

    private Stock buildDelistedStock(String symbol, Market market, LocalDate delistedAt) {
        return Stock.builder()
                .symbol(symbol)
                .market(market)
                .assetType(AssetType.STOCK)
                .active(false)
                .delistedAt(delistedAt)
                .build();
    }

    @Nested
    @DisplayName("resolveCap — 여름(EDT, UTC-4) 케이스")
    class SummerEdt {

        // 2026-07-20T17:00:00Z == 2026-07-20 13:00 EDT(장중) == 2026-07-21 02:00 KST(크론 발화 시각)
        private final Clock clock =
                Clock.fixed(Instant.parse("2026-07-20T17:00:00Z"), ZoneId.of("America/New_York"));

        @Test
        @DisplayName("해외 종목 — ET 전일(2026-07-19) 상한, ET 당일(장중) 미포함")
        void overseas_capIsEtYesterday() {
            Stock stock = buildStock("AAPL", Market.NASDAQ);

            LocalDate cap = runner(clock).resolveCap(stock, "daily_ohlcv");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 7, 19));
            assertThat(cap).isNotEqualTo(LocalDate.of(2026, 7, 20));
        }

        @Test
        @DisplayName(
                "국내 credit_balance — KST 당일(2026-07-21) 상한, 기존 KST 벽시계 동작 회귀 없음(REQ-AM2-007 무변경)")
        void domestic_capIsKstToday() {
            Stock stock = buildStock("005930", Market.KOSPI);

            LocalDate cap = runner(clock).resolveCap(stock, "credit_balance");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 7, 21));
        }
    }

    @Nested
    @DisplayName("resolveCap — 겨울(EST, UTC-5) 케이스")
    class WinterEst {

        // 2026-01-19T17:00:00Z == 2026-01-19 12:00 EST(장중) == 2026-01-20 02:00 KST(크론 발화 시각)
        private final Clock clock =
                Clock.fixed(Instant.parse("2026-01-19T17:00:00Z"), ZoneId.of("America/New_York"));

        @Test
        @DisplayName("해외 종목 — ET 전일(2026-01-18) 상한, ET 당일(장중) 미포함")
        void overseas_capIsEtYesterday() {
            Stock stock = buildStock("AAPL", Market.NYSE);

            LocalDate cap = runner(clock).resolveCap(stock, "daily_ohlcv");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 1, 18));
            assertThat(cap).isNotEqualTo(LocalDate.of(2026, 1, 19));
        }

        @Test
        @DisplayName("국내 credit_balance — KST 당일(2026-01-20) 상한(REQ-AM2-007 무변경)")
        void domestic_capIsKstToday() {
            Stock stock = buildStock("005930", Market.KOSDAQ);

            LocalDate cap = runner(clock).resolveCap(stock, "credit_balance");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 1, 20));
        }

        @Test
        @DisplayName("AMEX도 해외 시장으로 취급되어 ET 전일 상한이 적용된다")
        void amex_treatedAsOverseas() {
            Stock stock = buildStock("SPY", Market.AMEX);

            LocalDate cap = runner(clock).resolveCap(stock, "daily_ohlcv");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 1, 18));
        }
    }

    @Nested
    @DisplayName("runFor — 시장별 캡이 filler/walkGapForward 양쪽에 동일하게 주입된다")
    class RunForIntegration {

        // 2026-07-20T17:00:00Z == 2026-07-21 02:00 KST
        private final Clock clock =
                Clock.fixed(Instant.parse("2026-07-20T17:00:00Z"), ZoneId.of("America/New_York"));

        @Test
        @DisplayName("해외 종목 statuses만 있을 때 walkGapForward에 ET 전일 상한이 전달된다")
        void overseasOnly_walkGapForwardReceivesEtYesterday() {
            Stock stock = buildStock("AAPL", Market.NASDAQ);
            BackfillStatus status = buildStatus("AAPL", "daily_ohlcv");
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "daily_ohlcv"))
                    .thenReturn(List.of(status));
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "investor_trend"))
                    .thenReturn(List.of());
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "credit_balance"))
                    .thenReturn(List.of());
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "short_sale_domestic"))
                    .thenReturn(List.of());

            runner(clock).runFor(Map.of("AAPL", stock), session);

            verify(coveredRangeService)
                    .walkGapForward(
                            any(),
                            any(),
                            eq(LocalDate.of(2026, 7, 19)),
                            eq(CoveredCalendarDomain.OVERSEAS));
            verify(coveredRangeService, never())
                    .walkGapForward(any(), any(), eq(LocalDate.of(2026, 7, 20)), any());
        }

        @Test
        @DisplayName(
                "국내 종목 daily_ohlcv statuses만 있을 때 walkGapForward에 확정 거래일 상한 C(t)가 전달된다"
                        + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007)")
        void domesticOnly_walkGapForwardReceivesConfirmedTradeDate() {
            Stock stock = buildStock("005930", Market.KOSPI);
            BackfillStatus status = buildStatus("005930", "daily_ohlcv");
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "daily_ohlcv"))
                    .thenReturn(List.of(status));
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "investor_trend"))
                    .thenReturn(List.of());
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "credit_balance"))
                    .thenReturn(List.of());
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "short_sale_domestic"))
                    .thenReturn(List.of());

            runner(clock).runFor(Map.of("005930", stock), session);

            verify(coveredRangeService)
                    .walkGapForward(
                            any(), any(), eq(CONFIRMED), eq(CoveredCalendarDomain.DOMESTIC));
        }

        @Test
        @DisplayName("AMEX 종목도 해외 도메인으로 공급된다(신규 매핑 상수 없이 OVERSEAS_MARKETS 재사용)")
        void amexStock_suppliesOverseasDomain() {
            Stock stock = buildStock("SPY", Market.AMEX);
            BackfillStatus status = buildStatus("SPY", "daily_ohlcv");
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "daily_ohlcv"))
                    .thenReturn(List.of(status));
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "investor_trend"))
                    .thenReturn(List.of());
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "credit_balance"))
                    .thenReturn(List.of());
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "short_sale_domestic"))
                    .thenReturn(List.of());

            runner(clock).runFor(Map.of("SPY", stock), session);

            verify(coveredRangeService)
                    .walkGapForward(
                            any(), any(), any(LocalDate.class), eq(CoveredCalendarDomain.OVERSEAS));
        }
    }

    @Nested
    @DisplayName(
            "resolveCap — 상폐일(delisted_at) clamp (SPEC-COLLECTOR-BACKFILL-014 REQ-BACKFILL-179/182,"
                    + " AC-4/AC-5, EC-1/EC-2/EC-5)")
    class DelistedAtClamp {

        // 2026-07-20T17:00:00Z == 2026-07-21 02:00 KST(크론 발화 시각), ET 전일 = 2026-07-19(장중)
        private final Clock clock =
                Clock.fixed(Instant.parse("2026-07-20T17:00:00Z"), ZoneId.of("America/New_York"));

        @Test
        @DisplayName(
                "AC-4 — 국내 상폐 확정 종목(delisted_at < 오늘)은 상한이 delisted_at으로 clamp됨"
                        + " (min(오늘, delisted_at))")
        void domestic_delistedBeforeToday_capClampedToDelistedAt() {
            Stock stock = buildDelistedStock("010620", Market.KOSPI, LocalDate.of(2025, 12, 15));

            LocalDate cap = runner(clock).resolveCap(stock, "credit_balance");

            assertThat(cap).isEqualTo(LocalDate.of(2025, 12, 15));
        }

        @Test
        @DisplayName("AC-5 — delisted_at이 NULL이면 기존 상한(오늘 KST)을 그대로 유지(정확성 무저하)")
        void domestic_delistedAtNull_keepsExistingCap() {
            Stock stock = buildStock("005930", Market.KOSPI);

            LocalDate cap = runner(clock).resolveCap(stock, "credit_balance");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 7, 21));
        }

        @Test
        @DisplayName("EC-1 — delisted_at이 기존 상한(오늘)과 정확히 같으면 clamp 미발동, 기존 상한 유지")
        void domestic_delistedAtEqualsToday_noClampApplied() {
            Stock stock = buildDelistedStock("010620", Market.KOSPI, LocalDate.of(2026, 7, 21));

            LocalDate cap = runner(clock).resolveCap(stock, "credit_balance");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 7, 21));
        }

        @Test
        @DisplayName("EC-2 — delisted_at이 기존 상한보다 미래면 clamp 미발동, 오늘까지 정상 수집")
        void domestic_delistedAtInFuture_noClampApplied() {
            Stock stock = buildDelistedStock("010620", Market.KOSPI, LocalDate.of(2026, 8, 1));

            LocalDate cap = runner(clock).resolveCap(stock, "credit_balance");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 7, 21));
        }

        @Test
        @DisplayName("EC-5 — 해외 상폐 종목은 상한이 min(ET−1, delisted_at)으로 산정됨")
        void overseas_delistedBeforeEtYesterday_capClampedToDelistedAt() {
            Stock stock = buildDelistedStock("AAPL", Market.NASDAQ, LocalDate.of(2025, 12, 15));

            LocalDate cap = runner(clock).resolveCap(stock, "daily_ohlcv");

            assertThat(cap).isEqualTo(LocalDate.of(2025, 12, 15));
        }

        @Test
        @DisplayName("해외 상폐 종목이라도 delisted_at이 ET−1보다 미래면 clamp 미발동, ET−1 유지")
        void overseas_delistedAfterEtYesterday_noClampApplied() {
            Stock stock = buildDelistedStock("AAPL", Market.NASDAQ, LocalDate.of(2026, 7, 20));

            LocalDate cap = runner(clock).resolveCap(stock, "daily_ohlcv");

            assertThat(cap).isEqualTo(LocalDate.of(2026, 7, 19));
        }

        @Test
        @DisplayName(
                "AC-4 통합 — runFor가 walkGapForward에 clamp된 상한(delisted_at)을 전달한다"
                        + "(filler 생성자·walkGapForward 양쪽 동일 값 주입 설계 보존)")
        void runFor_walkGapForwardReceivesClampedCap() {
            Stock stock = buildDelistedStock("010620", Market.KOSPI, LocalDate.of(2025, 12, 15));
            BackfillStatus status = buildStatus("010620", "credit_balance");
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "daily_ohlcv"))
                    .thenReturn(List.of());
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "investor_trend"))
                    .thenReturn(List.of());
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "credit_balance"))
                    .thenReturn(List.of(status));
            when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById(
                            "STOCK", "short_sale_domestic"))
                    .thenReturn(List.of());

            runner(clock).runFor(Map.of("010620", stock), session);

            verify(coveredRangeService)
                    .walkGapForward(
                            any(),
                            any(),
                            eq(LocalDate.of(2025, 12, 15)),
                            eq(CoveredCalendarDomain.DOMESTIC));
        }
    }

    private BackfillStatus buildStatus(String symbol, String dataTable) {
        return BackfillStatus.builder()
                .targetType("STOCK")
                .targetCode(symbol)
                .dataTable(dataTable)
                .status(BackfillStatusType.IN_PROGRESS)
                .staleCount(0)
                .attemptCount(0)
                .lastRowCount(0)
                .build();
    }

    @Nested
    @DisplayName(
            "resolveCap — 국내 세 테이블 상한 = C(t) (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007, AC-AM2-007)")
    class ConfirmedTradeDateCap {

        private static final ZoneId KST = ZoneId.of("Asia/Seoul");

        private static final List<String> CONFIRMED_CAP_TABLES =
                List.of("daily_ohlcv", "investor_trend", "short_sale_domestic");

        /** 2026-12-01 ~ 12-31 평일 개장·주말 휴장 KRX 캘린더. */
        private Map<LocalDate, Boolean> decemberWeekdays() {
            return LocalDate.of(2026, 12, 1)
                    .datesUntil(LocalDate.of(2027, 1, 1))
                    .collect(
                            Collectors.toMap(
                                    Function.identity(),
                                    d ->
                                            d.getDayOfWeek() != DayOfWeek.SATURDAY
                                                    && d.getDayOfWeek() != DayOfWeek.SUNDAY));
        }

        /** 실제 {@link MarketSessionGate}로 C(t)를 계산하는 실행기 — 게이트·가드·실행기가 같은 시계를 쓴다. */
        private StockCoveredGapWalkRunner runnerAt(
                String kstDateTime, Map<LocalDate, Boolean> cal) {
            Clock clock =
                    Clock.fixed(LocalDateTime.parse(kstDateTime).atZone(KST).toInstant(), KST);
            MarketSessionGate gate =
                    new MarketSessionGate(
                            new SimpleMeterRegistry(),
                            new KisMarketSchedule(clock),
                            clock,
                            mock(MarketCalendarRepository.class));
            if (cal != null) {
                gate.updateCalendar(cal);
            }
            return runner(clock, gate);
        }

        @Test
        @DisplayName("화 02:00 백필 — 세 테이블 상한 = 금 12-11 (월 12-14 봉은 아직 복귀 전)")
        void tuesday0200_capIsFriday() {
            StockCoveredGapWalkRunner runner = runnerAt("2026-12-15T02:00:00", decemberWeekdays());
            Stock stock = buildStock("005930", Market.KOSPI);

            assertThat(CONFIRMED_CAP_TABLES)
                    .allSatisfy(
                            table ->
                                    assertThat(runner.resolveCap(stock, table))
                                            .as(table)
                                            .isEqualTo(LocalDate.of(2026, 12, 11)));
        }

        @Test
        @DisplayName("토 10:00·14:00 주말 백필 — 세 테이블 상한 = 목 12-17 (금 봉은 월 07:00까지 보류)")
        void saturday_capIsThursday() {
            Stock stock = buildStock("005930", Market.KOSDAQ);
            StockCoveredGapWalkRunner at10 = runnerAt("2026-12-19T10:00:00", decemberWeekdays());
            StockCoveredGapWalkRunner at14 = runnerAt("2026-12-19T14:00:00", decemberWeekdays());

            assertThat(CONFIRMED_CAP_TABLES)
                    .allSatisfy(
                            table -> {
                                assertThat(at10.resolveCap(stock, table))
                                        .as(table + " 10:00")
                                        .isEqualTo(LocalDate.of(2026, 12, 17));
                                assertThat(at14.resolveCap(stock, table))
                                        .as(table + " 14:00")
                                        .isEqualTo(LocalDate.of(2026, 12, 17));
                            });
        }

        @Test
        @DisplayName("credit_balance 상한은 변경 전과 같다 — 오늘(KST)")
        void creditBalance_capUnchanged() {
            StockCoveredGapWalkRunner runner = runnerAt("2026-12-15T02:00:00", decemberWeekdays());

            assertThat(runner.resolveCap(buildStock("005930", Market.KOSPI), "credit_balance"))
                    .isEqualTo(LocalDate.of(2026, 12, 15));
        }

        @Test
        @DisplayName("해외 종목 상한은 변경 전과 같다 — 세 테이블 이름이어도 ET 전일")
        void overseas_capUnchanged() {
            StockCoveredGapWalkRunner runner = runnerAt("2026-12-15T02:00:00", decemberWeekdays());

            // 2026-12-15 02:00 KST == 2026-12-14 12:00 EST → ET 전일 12-13
            assertThat(runner.resolveCap(buildStock("AAPL", Market.NASDAQ), "daily_ohlcv"))
                    .isEqualTo(LocalDate.of(2026, 12, 13));
        }

        @Test
        @DisplayName("상폐일이 C보다 이르면 상폐일이 상한 — min(C, delisted_at)")
        void delistedBeforeCap_clampsToDelistedAt() {
            StockCoveredGapWalkRunner runner = runnerAt("2026-12-15T02:00:00", decemberWeekdays());
            Stock delisted = buildDelistedStock("010620", Market.KOSPI, LocalDate.of(2026, 12, 10));

            assertThat(runner.resolveCap(delisted, "investor_trend"))
                    .isEqualTo(LocalDate.of(2026, 12, 10));
        }

        @Test
        @DisplayName("C(t) 계산 불가(캘린더 미로드) — 세 테이블 갭 워크는 건너뛰고 credit_balance는 그대로 돈다")
        void notComputable_skipsConfirmedTablesOnly() {
            // Arrange
            StockCoveredGapWalkRunner runner = runnerAt("2026-12-19T10:00:00", null);
            Stock stock = buildStock("005930", Market.KOSPI);
            for (String table :
                    List.of(
                            "daily_ohlcv",
                            "investor_trend",
                            "credit_balance",
                            "short_sale_domestic")) {
                when(backfillStatusRepository.findByTargetTypeAndDataTableOrderById("STOCK", table))
                        .thenReturn(List.of(buildStatus("005930", table)));
            }

            // Act
            runner.runFor(Map.of("005930", stock), session);

            // Assert — credit_balance 한 건만 walkGapForward까지 간다(상한 = 오늘 12-19)
            verify(coveredRangeService, times(1)).walkGapForward(any(), any(), any(), any());
            verify(coveredRangeService)
                    .walkGapForward(
                            any(),
                            any(),
                            eq(LocalDate.of(2026, 12, 19)),
                            eq(CoveredCalendarDomain.DOMESTIC));
        }
    }
}
