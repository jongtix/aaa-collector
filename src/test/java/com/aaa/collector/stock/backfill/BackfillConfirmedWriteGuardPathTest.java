package com.aaa.collector.stock.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aaa.collector.backfill.BackfillMetrics;
import com.aaa.collector.backfill.BackfillProperties;
import com.aaa.collector.backfill.BackfillStatus;
import com.aaa.collector.backfill.BackfillStatusRepository;
import com.aaa.collector.backfill.BackfillStatusType;
import com.aaa.collector.backfill.BackfillTerminationPolicy;
import com.aaa.collector.backfill.BackfillWindowAdvancer;
import com.aaa.collector.common.gate.ConfirmedWriteGuardFixtures;
import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.common.gate.FixedConfirmedTradeDateGate;
import com.aaa.collector.kis.gate.GuardedKisExecutor;
import com.aaa.collector.kis.gate.KeyLeaseRegistry;
import com.aaa.collector.kis.gate.KeyLeaseRegistry.LeaseSession;
import com.aaa.collector.observability.WatermarkSeries;
import com.aaa.collector.stock.InvestorTrend;
import com.aaa.collector.stock.ShortSaleDomestic;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.StockRepository;
import com.aaa.collector.stock.daily.DomesticDailyOhlcvCollectionService;
import com.aaa.collector.stock.daily.DomesticDailyOhlcvServiceFixtures;
import com.aaa.collector.stock.daily.KisDailyOhlcvResponse;
import com.aaa.collector.stock.daily.OverseasDailyOhlcvCollectionService;
import com.aaa.collector.stock.daily.ParsedOhlcvRow;
import com.aaa.collector.stock.daily.WarningCountingOhlcvInserter;
import com.aaa.collector.stock.enums.AssetType;
import com.aaa.collector.stock.enums.Market;
import com.aaa.collector.stock.supply.CreditBalanceCollectionService;
import com.aaa.collector.stock.supply.InvestorTrendCollectionService;
import com.aaa.collector.stock.supply.InvestorTrendInserter;
import com.aaa.collector.stock.supply.KisInvestorTrendResponse;
import com.aaa.collector.stock.supply.KisShortSaleResponse;
import com.aaa.collector.stock.supply.ShortSaleCollectionService;
import com.aaa.collector.stock.supply.ShortSaleInserter;
import com.aaa.collector.stock.supply.ShortSaleRowMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 백필 persist·갭 워크 경로가 저장 가드를 지나는지 확인한다 (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-005/007, AC-AM2-005).
 *
 * <p>캡·anchor(REQ-AM2-007)가 잘못 계산돼 C 이후 구간을 조회해도, 실제 수집 서비스의 fetch·persist 단계에서 가드가 C+1·오늘 행을 버린다는
 * 것을 백필 실행기({@link BackfillWindowExecutor})와 갭 워크 채우기({@link StockRangeCoveredGapFiller}) 양쪽에서 실제
 * 서비스로 확인한다. KIS 호출과 인서터만 목이다.
 */
@DisplayName("백필 persist·갭 워크 저장 가드 경로 (SPEC-COLLECTOR-AFTERMKT-002 AC-AM2-005)")
class BackfillConfirmedWriteGuardPathTest {

    /** C(t) = 2026-12-14(월). */
    private static final LocalDate C = LocalDate.of(2026, 12, 14);

    /** 오늘 = 2026-12-16(수) — C+1(12-15)과 오늘을 구분한다. */
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 16, 2, 0);

    /** 상한 계산이 틀렸다고 가정한 캡 — 오늘까지 조회하게 만든다. */
    private static final LocalDate WRONG_CAP = LocalDate.of(2026, 12, 16);

    private GuardedKisExecutor kis;
    private WarningCountingOhlcvInserter ohlcvInserter;
    private InvestorTrendInserter investorInserter;
    private ShortSaleInserter shortSaleInserter;
    private LeaseSession session;
    private BackfillWindowAdvancer advancer;
    private DomesticDailyOhlcvCollectionService dailyService;
    private InvestorTrendCollectionService investorService;
    private ShortSaleCollectionService shortSaleService;
    private DomesticConfirmedWriteGuard guard;

    private final Stock stock =
            Stock.builder()
                    .symbol("005930")
                    .nameKo("삼성전자")
                    .market(Market.KOSPI)
                    .assetType(AssetType.STOCK)
                    .active(true)
                    .build();

    @BeforeEach
    void setUp() {
        kis = mock(GuardedKisExecutor.class);
        ohlcvInserter = mock(WarningCountingOhlcvInserter.class);
        investorInserter = mock(InvestorTrendInserter.class);
        shortSaleInserter = mock(ShortSaleInserter.class);
        session = mock(LeaseSession.class);
        advancer = new BackfillWindowAdvancer(LocalDate.of(1950, 1, 1), 10);
        guard = ConfirmedWriteGuardFixtures.of(new FixedConfirmedTradeDateGate(C), NOW);
        KeyLeaseRegistry registry = mock(KeyLeaseRegistry.class);
        StockRepository stockRepository = mock(StockRepository.class);
        dailyService = DomesticDailyOhlcvServiceFixtures.withGuard(kis, ohlcvInserter, guard);
        investorService =
                new InvestorTrendCollectionService(
                        stockRepository, investorInserter, kis, registry, advancer, guard);
        shortSaleService =
                new ShortSaleCollectionService(
                        stockRepository,
                        new ShortSaleRowMapper(),
                        shortSaleInserter,
                        kis,
                        registry,
                        guard);
    }

    private static List<String> fourDates() {
        return List.of("20261216", "20261215", "20261214", "20261211");
    }

    private void stubDailyResponse() throws InterruptedException {
        List<KisDailyOhlcvResponse.DailyOhlcvRow> rows =
                fourDates().stream()
                        .map(
                                d ->
                                        new KisDailyOhlcvResponse.DailyOhlcvRow(
                                                d,
                                                "75000",
                                                "74000",
                                                "76000",
                                                "73000",
                                                "1000000",
                                                "75000000000",
                                                "N"))
                        .toList();
        when(kis.execute(
                        any(LeaseSession.class),
                        any(),
                        anyString(),
                        eq(KisDailyOhlcvResponse.class)))
                .thenReturn(new KisDailyOhlcvResponse("0", "MCA00000", "정상", rows));
    }

    private void stubInvestorResponse() throws InterruptedException {
        List<KisInvestorTrendResponse.InvestorTrendRow> rows =
                fourDates().stream()
                        .map(
                                d ->
                                        new KisInvestorTrendResponse.InvestorTrendRow(
                                                d,
                                                "1",
                                                "1",
                                                "1",
                                                "1",
                                                "1",
                                                "1",
                                                "5000000",
                                                "7267809113959"))
                        .toList();
        when(kis.execute(
                        any(LeaseSession.class),
                        any(),
                        anyString(),
                        eq(KisInvestorTrendResponse.class)))
                .thenReturn(new KisInvestorTrendResponse("0", "MCA00000", "정상", rows));
    }

    private void stubShortSaleResponse() throws InterruptedException {
        List<KisShortSaleResponse.ShortSaleRow> rows =
                fourDates().stream()
                        .map(
                                d ->
                                        new KisShortSaleResponse.ShortSaleRow(
                                                d,
                                                "12000",
                                                "3.5",
                                                "900000000",
                                                "4.2",
                                                "50000",
                                                "5.1",
                                                "3750000000",
                                                "6.3",
                                                "21500067"))
                        .toList();
        when(kis.execute(
                        any(LeaseSession.class),
                        any(),
                        anyString(),
                        eq(KisShortSaleResponse.class)))
                .thenReturn(new KisShortSaleResponse("0", "MCA00000", "정상", rows));
    }

    @SuppressWarnings("unchecked")
    private List<LocalDate> insertedOhlcvDates() {
        ArgumentCaptor<List<ParsedOhlcvRow>> rows = ArgumentCaptor.forClass(List.class);
        verify(ohlcvInserter)
                .insertBatch(any(), rows.capture(), eq(WatermarkSeries.DAILY_OHLCV_KRX));
        return rows.getValue().stream().map(ParsedOhlcvRow::tradeDate).toList();
    }

    private BackfillStatus status(String dataTable, LocalDate lastCollectedDate) {
        return BackfillStatus.builder()
                .targetType("STOCK")
                .targetCode("005930")
                .dataTable(dataTable)
                .status(BackfillStatusType.IN_PROGRESS)
                .lastCollectedDate(lastCollectedDate)
                .build();
    }

    @Nested
    @DisplayName("갭 워크 — 캡이 오늘까지여도 세 테이블 모두 C 이후 행을 저장하지 않는다")
    class GapWalkPath {

        private StockRangeCoveredGapFiller filler(String dataTable) {
            return new StockRangeCoveredGapFiller(
                    status(dataTable, LocalDate.of(2026, 11, 30)),
                    stock,
                    WRONG_CAP,
                    session,
                    dailyService,
                    mock(OverseasDailyOhlcvCollectionService.class),
                    investorService,
                    mock(CreditBalanceCollectionService.class),
                    shortSaleService);
        }

        @Test
        @DisplayName("daily_ohlcv — C−1·C 행만 INSERT")
        void dailyOhlcv() throws InterruptedException {
            stubDailyResponse();

            filler("daily_ohlcv").persistStep(LocalDate.of(2026, 12, 1));

            assertThat(insertedOhlcvDates())
                    .containsExactlyInAnyOrder(
                            LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 11));
        }

        @Test
        @DisplayName("investor_trend — C−1·C 행만 INSERT")
        @SuppressWarnings("unchecked")
        void investorTrend() throws InterruptedException {
            stubInvestorResponse();

            filler("investor_trend").persistStep(LocalDate.of(2026, 12, 1));

            ArgumentCaptor<List<InvestorTrend>> rows = ArgumentCaptor.forClass(List.class);
            verify(investorInserter).insertBatch(rows.capture());
            assertThat(rows.getValue())
                    .extracting(InvestorTrend::getTradeDate)
                    .containsExactlyInAnyOrder(
                            LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 11));
        }

        @Test
        @DisplayName("short_sale_domestic — C−1·C 행만 INSERT")
        @SuppressWarnings("unchecked")
        void shortSaleDomestic() throws InterruptedException {
            stubShortSaleResponse();

            filler("short_sale_domestic").persistStep(LocalDate.of(2026, 12, 1));

            ArgumentCaptor<List<ShortSaleDomestic>> rows = ArgumentCaptor.forClass(List.class);
            verify(shortSaleInserter).insertBatch(rows.capture());
            assertThat(rows.getValue())
                    .extracting(ShortSaleDomestic::getTradeDate)
                    .containsExactlyInAnyOrder(
                            LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 11));
        }
    }

    @Nested
    @DisplayName("백필 실행기 — fetchWindow → persistWindow 경로도 C 이후 행을 저장하지 않는다")
    class ExecutorPath {

        @Test
        @DisplayName("daily_ohlcv(GROUP_A 게이트 경로) — anchor가 C보다 늦어도 C−1·C 행만 INSERT")
        void dailyOhlcvThroughExecutor() throws InterruptedException {
            // Arrange — 진행점이 오늘(12-16)이라 nextAnchor = 12-15(C+1)로 조회하는 상황
            BackfillStatusRepository repository = mock(BackfillStatusRepository.class);
            BackfillStatus current = status("daily_ohlcv", WRONG_CAP);
            when(repository.findById(any())).thenReturn(Optional.of(current));
            BackfillWindowExecutor executor =
                    new BackfillWindowExecutor(
                            repository,
                            dailyService,
                            mock(OverseasDailyOhlcvCollectionService.class),
                            mock(BackfillTerminationPolicy.class),
                            advancer,
                            mock(BackfillMetrics.class),
                            mock(TransactionTemplate.class),
                            new BackfillProperties(),
                            List.of(
                                    new DailyOhlcvRouteHandler(
                                            dailyService,
                                            mock(OverseasDailyOhlcvCollectionService.class),
                                            advancer,
                                            guard)));
            stubDailyResponse();

            // Act
            FetchEnvelope envelope = executor.fetchWindow(current, stock, session);
            executor.persistWindow(current, stock, envelope);

            // Assert
            assertThat(insertedOhlcvDates())
                    .containsExactlyInAnyOrder(
                            LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 11));
        }
    }
}
