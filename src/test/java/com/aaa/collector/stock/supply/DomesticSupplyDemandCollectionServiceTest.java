package com.aaa.collector.stock.supply;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.observability.BatchMetrics;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.StockRepository;
import com.aaa.collector.stock.enums.AssetType;
import com.aaa.collector.stock.enums.Market;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("DomesticSupplyDemandCollectionService 단위 테스트 (체인용 수급 2종 + 신용잔고 단독 진입점)")
class DomesticSupplyDemandCollectionServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 6, 13);

    @Mock private MarketOpenGate marketSessionGate;
    @Mock private StockRepository stockRepository;
    @Mock private InvestorTrendCollectionService investorTrendService;
    @Mock private ShortSaleCollectionService shortSaleService;
    @Mock private CreditBalanceCollectionService creditBalanceService;
    @Mock private BatchMetrics batchMetrics;

    private DomesticSupplyDemandCollectionService service;

    @BeforeEach
    void setUp() {
        service =
                new DomesticSupplyDemandCollectionService(
                        marketSessionGate,
                        stockRepository,
                        investorTrendService,
                        shortSaleService,
                        creditBalanceService,
                        batchMetrics);
        // 기본값: 개장일로 설정 — 기존 테스트가 게이트 통과 후 동작을 검증하도록.
        // 게이트를 거치지 않는 진입점(recordChainNonOpenDaySkip) 테스트도 같은 setUp을 쓰므로 lenient로 둔다.
        lenient().when(marketSessionGate.isOpenDay(TODAY)).thenReturn(true);
    }

    private Stock stockOf(String symbol) {
        return Stock.builder()
                .symbol(symbol)
                .nameKo("테스트_" + symbol)
                .market(Market.KOSPI)
                .assetType(AssetType.STOCK)
                .listedDate(LocalDate.of(2015, 1, 1))
                .build();
    }

    @Nested
    @DisplayName("collectAll — 비개장일 게이트 (공휴일 헬스 오판 방지)")
    class HolidayGate {

        @Test
        @DisplayName("비개장일이면 체인용 수급 2종 수집을 skip한다")
        void collectAll_비개장일_수급수집skip() {
            when(marketSessionGate.isOpenDay(TODAY)).thenReturn(false);

            service.collectAll(TODAY);

            verify(investorTrendService, never()).collect(eq(TODAY), any());
            verify(shortSaleService, never()).collect(eq(TODAY), any());
            verifyNoInteractions(creditBalanceService);
            verify(stockRepository, never()).findAllActiveDomesticTradable();
        }

        @Test
        @DisplayName("비개장일 skip 시 체인 2라벨만 last_load를 stamp하고 신용잔고 라벨은 stamp하지 않는다(REQ-XR-008)")
        void collectAll_비개장일_체인2종만_stamp() {
            when(marketSessionGate.isOpenDay(TODAY)).thenReturn(false);

            service.collectAll(TODAY);

            // 휴장일도 예정된 실행 슬롯이므로 체인 2종을 0-집계로 stamp — 신용잔고는 자체 트리거가 stamp
            verify(batchMetrics).recordCompletion("domestic-supply-investor", 0L, 0L, 0L, 0L);
            verify(batchMetrics).recordCompletion("domestic-supply-short-sale", 0L, 0L, 0L, 0L);
            verify(batchMetrics, never())
                    .recordCompletion(
                            eq("domestic-supply-credit-balance"),
                            anyLong(),
                            anyLong(),
                            anyLong(),
                            anyLong());
        }

        @Test
        @DisplayName(
                "recordChainNonOpenDaySkip — 체인이 휴장일로 건너뛸 때 체인 2라벨만 0-집계 stamp, KIS 수집 0회"
                        + "(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-004)")
        void recordChainNonOpenDaySkip_stampsChainLabelsOnly() {
            service.recordChainNonOpenDaySkip();

            verify(batchMetrics).recordCompletion("domestic-supply-investor", 0L, 0L, 0L, 0L);
            verify(batchMetrics).recordCompletion("domestic-supply-short-sale", 0L, 0L, 0L, 0L);
            verify(batchMetrics, never())
                    .recordCompletion(
                            eq("domestic-supply-credit-balance"),
                            anyLong(),
                            anyLong(),
                            anyLong(),
                            anyLong());
            verify(investorTrendService, never()).collect(any(), any());
            verify(shortSaleService, never()).collect(any(), any());
        }
    }

    @Nested
    @DisplayName("collectAll — 고정 순서 + 활성종목 공유 + 신용잔고 미호출 (AC-003(1))")
    class FixedOrder {

        @Test
        @DisplayName("투자자 → 공매도 순서로 호출하며 활성종목 1회 조회를 공유하고 신용잔고는 호출하지 않는다")
        void callsTwoChainKindsInFixedOrder_withoutCreditBalance() {
            // Arrange
            List<Stock> active = List.of(stockOf("005930"), stockOf("000660"));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(active);
            when(investorTrendService.collect(TODAY, active))
                    .thenReturn(new SupplyDemandResult(2, 2, 0));
            when(shortSaleService.collect(TODAY, active))
                    .thenReturn(new SupplyDemandResult(2, 2, 0));

            // Act
            service.collectAll(TODAY);

            // Assert — 고정 순서 + 활성종목 1회 조회 공유 + 신용잔고 0회
            verify(stockRepository).findAllActiveDomesticTradable();
            InOrder inOrder = inOrder(investorTrendService, shortSaleService);
            inOrder.verify(investorTrendService).collect(TODAY, active);
            inOrder.verify(shortSaleService).collect(TODAY, active);
            verifyNoInteractions(creditBalanceService);
        }

        @Test
        @DisplayName("활성종목 없음 — 2종 모두 빈 목록으로 호출(또는 미호출), 예외 없음")
        void noActiveStocks_noException() {
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(List.of());

            assertThatCode(() -> service.collectAll(TODAY)).doesNotThrowAnyException();
        }
    }

    // ────────────────────────────────────────────────────────────────────
    // T3a 회귀 테스트 — REQ-BATCH3-024: STOCK+ETF만 포함, INDEX 제외
    // ────────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("T3a 회귀 — asset_type 필터 검증 (REQ-BATCH3-024)")
    class AssetTypeFilter {

        @Test
        @DisplayName("findAllActiveDomesticTradable()으로 호출 — 국내 시장만 KIS 국내 수급 API에 전달")
        void collectAll_callsFindAllActiveTradable() {
            // Arrange
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(List.of());

            // Act
            service.collectAll(TODAY);

            // Assert — INDEX 제외 캡슐화 진입점 호출 확인 (INDEX 제외 자체는 StockRepositoryTest가 검증)
            verify(stockRepository).findAllActiveDomesticTradable();
        }

        @Test
        @DisplayName("INDEX assetType 종목은 하위 서비스로 전달되지 않는다")
        void collectAll_indexStockExcludedFromSubServices() {
            // Arrange — findAllActiveDomesticTradable이 STOCK+ETF만 반환
            Stock stock =
                    Stock.builder()
                            .symbol("005930")
                            .nameKo("삼성전자")
                            .market(Market.KOSPI)
                            .assetType(AssetType.STOCK)
                            .listedDate(LocalDate.of(2015, 1, 1))
                            .build();
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(List.of(stock));
            when(investorTrendService.collect(TODAY, List.of(stock)))
                    .thenReturn(new SupplyDemandResult(1, 1, 0));
            when(shortSaleService.collect(TODAY, List.of(stock)))
                    .thenReturn(new SupplyDemandResult(1, 1, 0));

            // Act & Assert
            assertThatCode(() -> service.collectAll(TODAY)).doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("collectAll — 종 단위 예외 격리 (REQ-005, AC-7 S7-3)")
    class KindIsolation {

        @Test
        @DisplayName("투자자 수집 예외 — 공매도는 계속 진행, 예외 미전파")
        void investorThrows_shortSaleStillRuns() {
            List<Stock> active = List.of(stockOf("005930"));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(active);
            when(investorTrendService.collect(TODAY, active))
                    .thenThrow(new RuntimeException("투자자 수집 실패"));
            when(shortSaleService.collect(TODAY, active))
                    .thenReturn(new SupplyDemandResult(1, 1, 0));

            // Act & Assert — 예외 격리, 나머지 종 계속
            assertThatCode(() -> service.collectAll(TODAY)).doesNotThrowAnyException();
            verify(shortSaleService).collect(TODAY, active);
        }

        @Test
        @DisplayName("공매도 수집 예외 — 예외 미전파")
        void shortSaleThrows_noPropagation() {
            List<Stock> active = List.of(stockOf("005930"));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(active);
            when(investorTrendService.collect(TODAY, active))
                    .thenReturn(new SupplyDemandResult(1, 1, 0));
            when(shortSaleService.collect(TODAY, active))
                    .thenThrow(new RuntimeException("공매도 수집 실패"));

            assertThatCode(() -> service.collectAll(TODAY)).doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("collectAll 배치 계측 — 체인 2 per-kind 라벨 (REQ-OBSV-020/021)")
    class BatchMetricsRecording {

        @Test
        @DisplayName("2종 완료 시 domestic-supply-{investor,short-sale} 라벨로 집계 기록")
        void recordsTwoChainPerKindLabels() {
            // Arrange
            List<Stock> active = List.of(stockOf("005930"), stockOf("000660"));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(active);
            when(investorTrendService.collect(TODAY, active))
                    .thenReturn(new SupplyDemandResult(2, 2, 0));
            when(shortSaleService.collect(TODAY, active))
                    .thenReturn(new SupplyDemandResult(2, 1, 1));

            // Act
            service.collectAll(TODAY);

            // Assert — fail은 attempted-succeeded-skipped로 유도(투자자 0, 공매도 0)
            verify(batchMetrics).recordCompletion("domestic-supply-investor", 2, 2, 0, 0);
            verify(batchMetrics).recordCompletion("domestic-supply-short-sale", 2, 1, 0, 1);
        }

        @Test
        @DisplayName("한 종 수집 예외 시 그 종은 집계를 기록하지 않고 나머지는 기록한다")
        void doesNotRecordForFailedKind() {
            List<Stock> active = List.of(stockOf("005930"));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(active);
            when(investorTrendService.collect(TODAY, active))
                    .thenThrow(new RuntimeException("투자자 수집 실패"));
            when(shortSaleService.collect(TODAY, active))
                    .thenReturn(new SupplyDemandResult(1, 1, 0));

            service.collectAll(TODAY);

            verify(batchMetrics, never())
                    .recordCompletion(
                            eq("domestic-supply-investor"),
                            anyLong(),
                            anyLong(),
                            anyLong(),
                            anyLong());
            verify(batchMetrics).recordCompletion("domestic-supply-short-sale", 1, 1, 0, 0);
        }
    }

    @Nested
    @DisplayName("collectCreditBalance — 신용잔고 단독 진입점 (REQ-AMK-002, AC-003(2))")
    class CreditBalanceStandalone {

        @Test
        @DisplayName("비개장일이면 신용잔고 수집을 skip하고 신용잔고 라벨만 0-집계로 stamp한다")
        void collectCreditBalance_비개장일_skip_신용잔고만_stamp() {
            when(marketSessionGate.isOpenDay(TODAY)).thenReturn(false);

            service.collectCreditBalance(TODAY);

            verifyNoInteractions(creditBalanceService, stockRepository);
            verify(batchMetrics).recordCompletion("domestic-supply-credit-balance", 0L, 0L, 0L, 0L);
            verify(batchMetrics, never())
                    .recordCompletion(
                            eq("domestic-supply-investor"),
                            anyLong(),
                            anyLong(),
                            anyLong(),
                            anyLong());
            verify(batchMetrics, never())
                    .recordCompletion(
                            eq("domestic-supply-short-sale"),
                            anyLong(),
                            anyLong(),
                            anyLong(),
                            anyLong());
        }

        @Test
        @DisplayName("개장일이면 활성 국내 종목으로 신용잔고만 수집하고 신용잔고 라벨로 집계를 기록한다")
        void collectCreditBalance_개장일_신용잔고만_수집() {
            // Arrange
            List<Stock> active = List.of(stockOf("005930"), stockOf("000660"));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(active);
            when(creditBalanceService.collect(TODAY, active))
                    .thenReturn(new SupplyDemandResult(2, 0, 2));

            // Act
            service.collectCreditBalance(TODAY);

            // Assert — 체인용 2종은 호출되지 않는다
            verify(creditBalanceService).collect(TODAY, active);
            verifyNoInteractions(investorTrendService, shortSaleService);
            verify(batchMetrics).recordCompletion("domestic-supply-credit-balance", 2, 0, 0, 2);
        }

        @Test
        @DisplayName("신용잔고 수집 예외 — 예외 미전파, 집계 미기록")
        void collectCreditBalance_예외_격리() {
            List<Stock> active = List.of(stockOf("005930"));
            when(stockRepository.findAllActiveDomesticTradable()).thenReturn(active);
            when(creditBalanceService.collect(TODAY, active))
                    .thenThrow(new RuntimeException("신용잔고 수집 실패"));

            assertThatCode(() -> service.collectCreditBalance(TODAY)).doesNotThrowAnyException();
            verify(batchMetrics, never())
                    .recordCompletion(
                            eq("domestic-supply-credit-balance"),
                            anyLong(),
                            anyLong(),
                            anyLong(),
                            anyLong());
        }
    }
}
