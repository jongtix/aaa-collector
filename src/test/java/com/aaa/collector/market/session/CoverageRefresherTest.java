package com.aaa.collector.market.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aaa.collector.backfill.BackfillStatus;
import com.aaa.collector.backfill.BackfillStatusRepository;
import com.aaa.collector.backfill.BackfillStatusType;
import com.aaa.collector.kis.websocket.KisMarketSchedule;
import com.aaa.collector.market.calendar.MarketCalendarRepository;
import com.aaa.collector.observability.BackfillDensityMetrics;
import com.aaa.collector.observability.CoverageMetrics;
import com.aaa.collector.observability.WatermarkSeries;
import com.aaa.collector.schedule.BatchCrons;
import com.aaa.collector.stock.DailyOhlcvRepository;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.StockRepository;
import com.aaa.collector.stock.enums.AssetType;
import com.aaa.collector.stock.enums.Market;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
@DisplayName("CoverageRefresher — 일봉 커버리지 일1회 계산 (REQ-WM-010/011)")
class CoverageRefresherTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    @Mock private MarketSessionGate marketSessionGate;
    @Mock private UsMarketSessionGate usMarketSessionGate;
    @Mock private StockRepository stockRepository;
    @Mock private DailyOhlcvRepository dailyOhlcvRepository;
    @Mock private CoverageMetrics coverageMetrics;
    @Mock private BackfillStatusRepository backfillStatusRepository;
    @Mock private BackfillDensityMetrics densityMetrics;
    @Mock private TransactionTemplate transactionTemplate;

    @InjectMocks private CoverageRefresher refresher;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void stubTransactionTemplate() {
        // executeWithoutResult(Consumer<TransactionStatus>)를 즉시 동기 실행 — 실제 DB 트랜잭션 없이 콜백만 구동한다.
        Mockito.lenient()
                .doAnswer(
                        invocation -> {
                            Consumer<TransactionStatus> callback = invocation.getArgument(0);
                            callback.accept(Mockito.mock(TransactionStatus.class));
                            return null;
                        })
                .when(transactionTemplate)
                .executeWithoutResult(any());
    }

    private static Stock stock(long id, Market market) {
        return stock(id, market, LocalDate.of(2015, 1, 1));
    }

    private static Stock stock(long id, Market market, LocalDate listedDate) {
        return Stock.builder()
                .symbol("SYM" + id)
                .nameKo("종목" + id)
                .market(market)
                .assetType(AssetType.STOCK)
                .listedDate(listedDate)
                .build();
    }

    @Nested
    @DisplayName("KRX 커버리지 cron (SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-007(a), AC-007(1)(2))")
    class KrxCoverageCron {

        @Test
        @DisplayName("KRX_CRON은 매일 07:35 KST다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-012, AC-AM2-012)")
        void krxCron_is0735() {
            assertThat(CoverageRefresher.KRX_CRON).isEqualTo("0 35 7 * * *");
        }

        @Test
        @DisplayName("KRX 커버리지 발화 시각은 국내 일봉 체인 발화 시각보다 35분 뒤다")
        void krxCron_fires35MinutesAfterChain() {
            // Arrange — 2026-06-22(월) 0시 이후 각 cron의 첫 발화
            LocalDateTime mondayMidnight = LocalDateTime.of(2026, 6, 22, 0, 0);
            LocalDateTime chain =
                    CronExpression.parse(BatchCrons.DOMESTIC_DAILY_CHAIN_CRON).next(mondayMidnight);
            LocalDateTime coverage =
                    CronExpression.parse(CoverageRefresher.KRX_CRON).next(mondayMidnight);

            // Act
            Duration gap =
                    Duration.between(
                            Objects.requireNonNull(chain, "체인 발화 없음"),
                            Objects.requireNonNull(coverage, "커버리지 발화 없음"));

            // Assert
            assertThat(gap).isEqualTo(Duration.ofMinutes(35));
        }
    }

    @Nested
    @DisplayName(
            "KRX 커버리지 기준일 = 계산 시점의 확정 거래일 상한 C(t) (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-012,"
                    + " AC-AM2-012)")
    class KrxCoverageReferenceDate {

        /** 실행일 R = 2026-06-19(금), 직전 개장일 = 06-18(목), 그 전 개장일 = 06-17(수). */
        private final LocalDate runDay = LocalDate.of(2026, 6, 19);

        private final LocalDate priorOpenDay = LocalDate.of(2026, 6, 18);

        private final LocalDate secondPriorOpenDay = LocalDate.of(2026, 6, 17);

        /** 고정 Clock의 실제 {@link MarketSessionGate}로 조립한 refresher — 게이트 mock으로는 기준일 결정을 증명할 수 없다. */
        private CoverageRefresher refresherWithRealGateAt(
                LocalTime kstTime, Map<LocalDate, Boolean> calendar) {
            Clock clock = Clock.fixed(runDay.atTime(kstTime).atZone(KST).toInstant(), KST);
            MarketSessionGate realGate =
                    new MarketSessionGate(
                            new SimpleMeterRegistry(),
                            new KisMarketSchedule(clock),
                            clock,
                            Mockito.mock(MarketCalendarRepository.class));
            realGate.updateCalendar(calendar);
            when(stockRepository.findAllActiveDomesticTradable())
                    .thenReturn(List.of(stock(1, Market.KOSPI)));
            return new CoverageRefresher(
                    realGate,
                    usMarketSessionGate,
                    stockRepository,
                    dailyOhlcvRepository,
                    coverageMetrics,
                    backfillStatusRepository,
                    densityMetrics,
                    transactionTemplate);
        }

        private Map<LocalDate, Boolean> threeOpenDays() {
            return Map.of(
                    runDay, Boolean.TRUE,
                    priorOpenDay, Boolean.TRUE,
                    secondPriorOpenDay, Boolean.TRUE);
        }

        @Test
        @DisplayName("R 07:35(커버리지 cron) 계산 — 그날 체인이 적재한 직전 개장일(C)을 잰다")
        void at0735_measuresConfirmedTradeDate() {
            refresherWithRealGateAt(LocalTime.of(7, 35), threeOpenDays()).refreshKrxCoverage();

            verify(dailyOhlcvRepository)
                    .countDistinctStockIdsByTradeDateAndStockIdIn(
                            eq(priorOpenDay), anyCollection());
            verify(dailyOhlcvRepository, never())
                    .countDistinctStockIdsByTradeDateAndStockIdIn(eq(runDay), anyCollection());
        }

        @Test
        @DisplayName("R 06:59(체인 07:00 전) 계산 — 아직 수집하지 않은 직전 개장일이 아니라 그 전 개장일을 잰다")
        void at0659_measuresPreviousConfirmedTradeDate() {
            refresherWithRealGateAt(LocalTime.of(6, 59), threeOpenDays()).refreshKrxCoverage();

            verify(dailyOhlcvRepository)
                    .countDistinctStockIdsByTradeDateAndStockIdIn(
                            eq(secondPriorOpenDay), anyCollection());
            verify(dailyOhlcvRepository, never())
                    .countDistinctStockIdsByTradeDateAndStockIdIn(
                            eq(priorOpenDay), anyCollection());
        }

        @Test
        @DisplayName("C(t) 평가 날짜가 캘린더에 없으면 커버리지 계산을 건너뛴다(공유 게이지 기준일로 대체하지 않는다)")
        void calendarGap_skipsCoverage() {
            refresherWithRealGateAt(LocalTime.of(7, 35), Map.of(runDay, Boolean.TRUE))
                    .refreshKrxCoverage();

            verify(coverageMetrics, never()).setRatio(any(), any(Double.class));
        }
    }

    @Nested
    @DisplayName("KRX 커버리지")
    class KrxCoverage {

        @Test
        @DisplayName("확정 거래일 상한 C(t) 계산 불가면 계산을 스킵한다")
        void skipsWhenExpectedIsNull() {
            when(marketSessionGate.confirmedTradeDate()).thenReturn(Optional.empty());

            refresher.refreshKrxCoverage();

            verify(coverageMetrics, never()).setRatio(any(), any(Double.class));
        }

        @Test
        @DisplayName("유니버스 대비 커버리지 비율을 계산해 게이지에 반영한다")
        void computesRatioAndSetsGauge() {
            LocalDate expected = LocalDate.of(2026, 7, 3);
            List<Stock> universe =
                    List.of(
                            stock(1, Market.KOSPI),
                            stock(2, Market.KOSPI),
                            stock(3, Market.KOSDAQ));
            when(marketSessionGate.confirmedTradeDate()).thenReturn(Optional.of(expected));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(universe);
            when(dailyOhlcvRepository.countDistinctStockIdsByTradeDateAndStockIdIn(
                            eq(expected), anyCollection()))
                    .thenReturn(2L);

            refresher.refreshKrxCoverage();

            verify(coverageMetrics).setRatio(WatermarkSeries.DAILY_OHLCV_KRX, 2.0 / 3.0);
        }

        @Test
        @DisplayName("유니버스가 비면 0.0으로 설정한다 (0 나눗셈 방지)")
        void emptyUniverse_setsZero() {
            LocalDate expected = LocalDate.of(2026, 7, 3);
            when(marketSessionGate.confirmedTradeDate()).thenReturn(Optional.of(expected));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(List.of());

            refresher.refreshKrxCoverage();

            verify(coverageMetrics).setRatio(WatermarkSeries.DAILY_OHLCV_KRX, 0.0);
        }

        @Test
        @DisplayName(
                "REQ-ASSETSCOPE-008 — ETN·COMMODITY가 findAllActiveDomesticTradable() 유니버스에 포함되면"
                        + " KRX 커버리지 분모·비율 계산에 그대로 반영된다(SPEC-COLLECTOR-ASSETSCOPE-001)")
        void etnAndCommodity_includedInUniverse_reflectedInRatio() {
            LocalDate expected = LocalDate.of(2026, 7, 3);
            Stock stock = stock(1, Market.KOSPI);
            Stock etn =
                    Stock.builder()
                            .symbol("Q760009")
                            .nameKo("키움 CD금리투자 ETN")
                            .market(Market.KOSPI)
                            .assetType(AssetType.ETN)
                            .listedDate(LocalDate.of(2015, 1, 1))
                            .build();
            Stock commodity =
                    Stock.builder()
                            .symbol("M04020000")
                            .nameKo("금 99.99_1Kg")
                            .market(Market.KOSPI)
                            .assetType(AssetType.COMMODITY)
                            .listedDate(LocalDate.of(2015, 1, 1))
                            .build();
            List<Stock> universe = List.of(stock, etn, commodity);
            when(marketSessionGate.confirmedTradeDate()).thenReturn(Optional.of(expected));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(universe);
            when(dailyOhlcvRepository.countDistinctStockIdsByTradeDateAndStockIdIn(
                            eq(expected), anyCollection()))
                    .thenReturn(3L);

            refresher.refreshKrxCoverage();

            // 유니버스 분모(3)에 ETN·COMMODITY가 포함되어 비율이 1.0으로 계산됨(회귀 없이 편입 반영)
            verify(coverageMetrics).setRatio(WatermarkSeries.DAILY_OHLCV_KRX, 1.0);
        }

        @Test
        @DisplayName(
                "회귀 가드(T-003, REQ-WM2-004): KRX 경로는 usMarketSessionGate를 전혀 참조하지 않는다 — 국내 감시 불변")
        void krxPath_neverTouchesUsMarketSessionGate() {
            LocalDate expected = LocalDate.of(2026, 7, 3);
            when(marketSessionGate.confirmedTradeDate()).thenReturn(Optional.of(expected));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(List.of());

            refresher.refreshKrxCoverage();

            Mockito.verifyNoInteractions(usMarketSessionGate);
        }
    }

    @Nested
    @DisplayName("US 커버리지")
    class UsCoverage {

        @Test
        @DisplayName("직전 개장일(priorTradeDate) 없으면(null) 계산을 스킵한다 (T-004, REQ-WM2-005)")
        void skipsWhenExpectedIsNull() {
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(null);

            refresher.refreshUsCoverage();

            verify(coverageMetrics, never()).setRatio(any(), any(Double.class));
        }

        @Test
        @DisplayName(
                "유니버스 대비 커버리지 비율을 직전 개장일(priorTradeDate) 기준으로 계산해 게이지에 반영한다 (T-004, REQ-WM2-005, Decision 3)")
        void computesRatioAndSetsGauge() {
            LocalDate priorTradeDate = LocalDate.of(2026, 7, 2);
            List<Stock> universe = List.of(stock(1, Market.NASDAQ), stock(2, Market.NYSE));
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(priorTradeDate);
            when(stockRepository.findAllActiveOverseasTradable()).thenReturn(universe);
            when(dailyOhlcvRepository.countDistinctStockIdsByTradeDateAndStockIdIn(
                            eq(priorTradeDate), anyCollection()))
                    .thenReturn(2L);

            refresher.refreshUsCoverage();

            verify(coverageMetrics).setRatio(WatermarkSeries.DAILY_OHLCV_US, 1.0);
            // computeExpectedTradeDate()는 더 이상 US 커버리지 분모로 사용되지 않는다(단일 소스 후퇴, Decision 3)
            verify(usMarketSessionGate, never()).computeExpectedTradeDate();
        }
    }

    @Nested
    @DisplayName("밀도 게이지 A/B (SPEC-COLLECTOR-BACKFILL-010 REQ-BACKFILL-154/-155, AC-7/AC-8/AC-9)")
    class DensityGauges {

        @Test
        @DisplayName("AC-7: 미국은 항상 신뢰 하한 존재(벽) — 하한 미달 종목만 게이지 A 카운트")
        void us_belowFloor_countsOnlyBelowFloorStocks() {
            Stock nvda = stock(1, Market.NASDAQ); // listed_date=2015-01-01 (테스트 fixture 고정값)
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(null);
            when(stockRepository.findAllActiveOverseasTradable()).thenReturn(List.of(nvda));
            // MIN(trade_date) > floor(listed_date=2015-01-01) → 하한 미달
            when(dailyOhlcvRepository.findMinMaxCountByStockIds(anyCollection()))
                    .thenReturn(
                            List.<Object[]>of(
                                    new Object[] {
                                        nvda.getId(),
                                        LocalDate.of(2016, 1, 1),
                                        LocalDate.of(2020, 1, 1),
                                        100
                                    }));
            when(dailyOhlcvRepository.findDistinctTradeDatesByStockIds(anyCollection()))
                    .thenReturn(List.of(LocalDate.of(2016, 1, 1), LocalDate.of(2020, 1, 1)));
            when(backfillStatusRepository.findVerifiedBaseline(any(), any(), any()))
                    .thenReturn(Optional.empty()); // 검증 기준선 없음 — wallFloor 단독 사용

            refresher.refreshUsCoverage();

            verify(densityMetrics).setBelowFloorCount(WatermarkSeries.DAILY_OHLCV_US, 1L);
        }

        @Test
        @DisplayName("EC-5: 국내 미검증 레거시(검증 기준선 없음) — 게이지 A 모집단 제외(영구 오탐 차단)")
        void domestic_noVerifiedBaseline_excludedFromGaugeA() {
            Stock samsung = stock(1, Market.KOSPI);
            when(marketSessionGate.confirmedTradeDate()).thenReturn(Optional.empty());
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(List.of(samsung));
            when(dailyOhlcvRepository.findMinMaxCountByStockIds(anyCollection()))
                    .thenReturn(
                            List.<Object[]>of(
                                    new Object[] {
                                        samsung.getId(),
                                        LocalDate.of(1990, 3, 5),
                                        LocalDate.of(2020, 1, 1),
                                        1000
                                    }));
            when(dailyOhlcvRepository.findDistinctTradeDatesByStockIds(anyCollection()))
                    .thenReturn(List.of(LocalDate.of(1990, 3, 5)));
            when(backfillStatusRepository.findVerifiedBaseline(any(), any(), any()))
                    .thenReturn(Optional.empty()); // 검증 기준선 없음

            refresher.refreshKrxCoverage();

            verify(densityMetrics).setBelowFloorCount(WatermarkSeries.DAILY_OHLCV_KRX, 0L);
        }

        @Test
        @DisplayName("AC-8: 캘린더 합집합 대비 구간 내 부재 거래일 있는 종목 — 게이지 B 카운트")
        void internalGap_counted() {
            Stock nvda = stock(1, Market.NASDAQ);
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(null);
            when(stockRepository.findAllActiveOverseasTradable()).thenReturn(List.of(nvda));
            // 구간 [1/1, 1/4] 캘린더 4일 존재, 보유 3행 → 구멍 1
            when(dailyOhlcvRepository.findMinMaxCountByStockIds(anyCollection()))
                    .thenReturn(
                            List.<Object[]>of(
                                    new Object[] {
                                        nvda.getId(),
                                        LocalDate.of(2020, 1, 1),
                                        LocalDate.of(2020, 1, 4),
                                        3
                                    }));
            when(dailyOhlcvRepository.findDistinctTradeDatesByStockIds(anyCollection()))
                    .thenReturn(
                            List.of(
                                    LocalDate.of(2020, 1, 1),
                                    LocalDate.of(2020, 1, 2),
                                    LocalDate.of(2020, 1, 3),
                                    LocalDate.of(2020, 1, 4)));

            refresher.refreshUsCoverage();

            verify(densityMetrics).setInternalGapCount(WatermarkSeries.DAILY_OHLCV_US, 1L);
        }

        @Test
        @DisplayName("이슈#96 회귀: 검증 기준선이 wallFloor보다 나중이면 그 기준선을 채택 — 아카이브 소진 종목 오탐 차단")
        void us_verifiedBaselineLaterThanWallFloor_raisesFloorAndClearsFalsePositive() {
            // wall(2007-08-20)보다 이전인 listed_date를 부여해 보정 없이 wallFloor=wall이 되게 한다
            Stock stock = stock(1, Market.NASDAQ, LocalDate.of(1990, 1, 1));
            LocalDate verifiedBaseline = LocalDate.of(2010, 6, 29); // 실제 IPO — 검증된 아카이브 소진 지점
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(null);
            when(stockRepository.findAllActiveOverseasTradable()).thenReturn(List.of(stock));
            // MIN(trade_date) == verifiedBaseline — 보유 최과거가 곧 검증된 실제 IPO
            when(dailyOhlcvRepository.findMinMaxCountByStockIds(anyCollection()))
                    .thenReturn(
                            List.<Object[]>of(
                                    new Object[] {
                                        stock.getId(),
                                        verifiedBaseline,
                                        LocalDate.of(2020, 1, 1),
                                        100
                                    }));
            when(dailyOhlcvRepository.findDistinctTradeDatesByStockIds(anyCollection()))
                    .thenReturn(List.of(verifiedBaseline));
            when(backfillStatusRepository.findVerifiedBaseline(any(), any(), any()))
                    .thenReturn(Optional.of(verifiedBaseline));

            refresher.refreshUsCoverage();

            // 수정 전에는 wallFloor(2007-08-20) < MIN(trade_date)(2010-06-29)로 오탐 카운트(1)됨
            verify(densityMetrics).setBelowFloorCount(WatermarkSeries.DAILY_OHLCV_US, 0L);
        }

        @Test
        @DisplayName("검증 기준선이 wallFloor보다 이전이면 wallFloor를 유지 — 하향 회귀 금지")
        void us_verifiedBaselineEarlierThanWallFloor_neverRegressesFloor() {
            Stock stock = stock(1, Market.NASDAQ); // listed_date=2015-01-01 → wallFloor=2015-01-01
            LocalDate verifiedBaseline = LocalDate.of(2010, 1, 1); // wallFloor보다 이전(오래된 값)
            // MIN(trade_date) == listed_date로 두어 listed_date 하향 보정(REQ-159)이 별도로 트리거되지 않게 한다
            // (하향 보정이 걸리면 listed_date 자체가 minTradeDate로 바뀌어 이 테스트가 검증하려는
            // "verifiedBaseline < wallFloor일 때 wallFloor 유지" 시나리오와 뒤섞인다).
            LocalDate minTradeDate = LocalDate.of(2015, 1, 1);
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(null);
            when(stockRepository.findAllActiveOverseasTradable()).thenReturn(List.of(stock));
            when(dailyOhlcvRepository.findMinMaxCountByStockIds(anyCollection()))
                    .thenReturn(
                            List.<Object[]>of(
                                    new Object[] {
                                        stock.getId(), minTradeDate, LocalDate.of(2020, 1, 1), 100
                                    }));
            when(dailyOhlcvRepository.findDistinctTradeDatesByStockIds(anyCollection()))
                    .thenReturn(List.of(minTradeDate));
            when(backfillStatusRepository.findVerifiedBaseline(any(), any(), any()))
                    .thenReturn(Optional.of(verifiedBaseline));

            refresher.refreshUsCoverage();

            // wallFloor(2015-01-01)를 유지하면 minTradeDate(2015-01-01)와 동일해 미달이 아니므로 0.
            // 만약 버그처럼 verifiedBaseline(2010-01-01)으로 하향 회귀했다면 minTradeDate(2015)가 이를 초과해 1로 오카운트된다.
            verify(densityMetrics).setBelowFloorCount(WatermarkSeries.DAILY_OHLCV_US, 0L);
        }

        @Test
        @DisplayName("AC-9: 유니버스가 비면 게이지 A/B 모두 0으로 설정한다")
        void emptyUniverse_setsBothGaugesZero() {
            when(marketSessionGate.confirmedTradeDate()).thenReturn(Optional.empty());
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(List.of());

            refresher.refreshKrxCoverage();

            verify(densityMetrics).setBelowFloorCount(WatermarkSeries.DAILY_OHLCV_KRX, 0L);
            verify(densityMetrics).setInternalGapCount(WatermarkSeries.DAILY_OHLCV_KRX, 0L);
        }
    }

    @Nested
    @DisplayName(
            "listed_date 하향 보정 + 표적 재처리 (SPEC-COLLECTOR-BACKFILL-010 REQ-BACKFILL-159/-160, AC-16/AC-17,"
                    + " EC-14)")
    class ListedDateCorrectionAndTargetedReset {

        @Test
        @DisplayName("AC-16(a): MIN(trade_date) < listed_date → managed 인스턴스에 하향 보정 적용(원자적 트랜잭션)")
        void minBeforeListedDate_correctsManagedInstance() {
            Stock pltr = stock(1, Market.NASDAQ); // listed_date=2015-01-01 fixture
            Stock managedPltr = stock(1, Market.NASDAQ);
            LocalDate trueMin = LocalDate.of(2010, 9, 30); // 과대평가 사례 — 진짜 IPO가 더 이름
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(null);
            when(stockRepository.findAllActiveOverseasTradable()).thenReturn(List.of(pltr));
            when(dailyOhlcvRepository.findMinMaxCountByStockIds(anyCollection()))
                    .thenReturn(
                            List.<Object[]>of(
                                    new Object[] {
                                        pltr.getId(), trueMin, LocalDate.of(2020, 1, 1), 100
                                    }));
            when(dailyOhlcvRepository.findDistinctTradeDatesByStockIds(anyCollection()))
                    .thenReturn(List.of(trueMin));
            when(stockRepository.findById(pltr.getId())).thenReturn(Optional.of(managedPltr));

            refresher.refreshUsCoverage();

            // managed 인스턴스가 실제로 하향 보정됨(영속 대상)
            assertThat(managedPltr.getListedDate()).isEqualTo(trueMin);
            // 호출자 detached 인스턴스도 이번 cron 실행 내 즉시 갱신되어 게이지 계산에 반영됨
            assertThat(pltr.getListedDate()).isEqualTo(trueMin);
        }

        @Test
        @DisplayName("AC-17: 보정된 종목의 GROUP_A daily_ohlcv backfill_status만 표적 리셋")
        void correctedStock_resetsTargetedBackfillStatus() {
            Stock pltr = stock(1, Market.NASDAQ);
            Stock managedPltr = stock(1, Market.NASDAQ);
            LocalDate trueMin = LocalDate.of(2010, 9, 30);
            BackfillStatus completedStatus =
                    BackfillStatus.builder()
                            .targetType("STOCK")
                            .targetCode("SYM1")
                            .dataTable("daily_ohlcv")
                            .status(BackfillStatusType.COMPLETED)
                            .build();
            BackfillStatus spyStatus = Mockito.spy(completedStatus);
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(null);
            when(stockRepository.findAllActiveOverseasTradable()).thenReturn(List.of(pltr));
            when(dailyOhlcvRepository.findMinMaxCountByStockIds(anyCollection()))
                    .thenReturn(
                            List.<Object[]>of(
                                    new Object[] {
                                        pltr.getId(), trueMin, LocalDate.of(2020, 1, 1), 100
                                    }));
            when(dailyOhlcvRepository.findDistinctTradeDatesByStockIds(anyCollection()))
                    .thenReturn(List.of(trueMin));
            when(stockRepository.findById(pltr.getId())).thenReturn(Optional.of(managedPltr));
            when(backfillStatusRepository.findByTargetTypeAndTargetCodeAndDataTable(
                            "STOCK", "SYM1", "daily_ohlcv"))
                    .thenReturn(Optional.of(spyStatus));

            refresher.refreshUsCoverage();

            verify(spyStatus).resetForReprocess();
        }

        @Test
        @DisplayName("AC-16(c)/(d): 정상(MIN>listed_date) 또는 데이터 없음 — 상향 보정·표적 리셋 모두 미발생")
        void normalOrNoData_neverCorrectsOrResets() {
            Stock stock = stock(1, Market.NASDAQ); // listed_date=2015-01-01
            when(usMarketSessionGate.computePriorTradeDate()).thenReturn(null);
            when(stockRepository.findAllActiveOverseasTradable()).thenReturn(List.of(stock));
            // MIN > listed_date(2015-01-01) — 정상 케이스, 상향 보정 없음
            when(dailyOhlcvRepository.findMinMaxCountByStockIds(anyCollection()))
                    .thenReturn(
                            List.<Object[]>of(
                                    new Object[] {
                                        stock.getId(),
                                        LocalDate.of(2016, 1, 1),
                                        LocalDate.of(2020, 1, 1),
                                        100
                                    }));
            when(dailyOhlcvRepository.findDistinctTradeDatesByStockIds(anyCollection()))
                    .thenReturn(List.of(LocalDate.of(2016, 1, 1)));

            refresher.refreshUsCoverage();

            verify(stockRepository, never()).findById(any());
            verify(backfillStatusRepository, never())
                    .findByTargetTypeAndTargetCodeAndDataTable(any(), any(), any());
            assertThat(stock.getListedDate()).isEqualTo(LocalDate.of(2015, 1, 1)); // 불변
        }
    }
}
