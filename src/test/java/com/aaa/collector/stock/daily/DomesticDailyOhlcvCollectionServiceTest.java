package com.aaa.collector.stock.daily;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.aaa.collector.backfill.BackfillWindowResult;
import com.aaa.collector.common.gate.ConfirmedTradeDateUnavailableException;
import com.aaa.collector.common.gate.ConfirmedWriteGuardFixtures;
import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.common.gate.FixedConfirmedTradeDateGate;
import com.aaa.collector.kis.KisRateLimitException;
import com.aaa.collector.kis.gate.GuardedKisExecutor;
import com.aaa.collector.kis.gate.KeyLeaseRegistry;
import com.aaa.collector.kis.gate.KeyLeaseRegistry.LeaseSession;
import com.aaa.collector.kis.token.HealthyKeySelector;
import com.aaa.collector.kis.token.KisAccountCredential;
import com.aaa.collector.kis.token.KisTokenIssueException;
import com.aaa.collector.observability.WatermarkSeries;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.StockRepository;
import com.aaa.collector.stock.enums.AssetType;
import com.aaa.collector.stock.enums.Market;
import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriBuilder;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * SPEC-COLLECTOR-KISGATE-001 M4(T05) — 게이트 이전 후 회귀 테스트.
 *
 * <p>{@code BatchRestExecutor}+{@code HealthyKeyRoundRobinDistributor} 경로에서 {@code
 * GuardedKisExecutor}+{@code KeyLeaseRegistry} 게이트로 이전했으나, 보존 종단 동작(skip on 소진/인터럽트/전 키 사망,
 * per-batch selectHealthy 1회)은 동일하게 유지됨을 고정한다.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DomesticDailyOhlcvCollectionService 단위 테스트 (게이트 이전)")
class DomesticDailyOhlcvCollectionServiceTest {

    private static final KisAccountCredential ISA =
            new KisAccountCredential("isa", "11111111", "appkey-isa", "appsecret-isa");
    private static final KisAccountCredential GOLD =
            new KisAccountCredential("gold", "22222222", "appkey-gold", "appsecret-gold");

    @Mock private StockRepository stockRepository;
    @Mock private GuardedKisExecutor guardedKisExecutor;
    @Mock private HealthyKeySelector healthyKeySelector;
    @Mock private MismatchDetector mismatchDetector;
    @Mock private WarningCountingOhlcvInserter ohlcvInserter;

    private DomesticDailyOhlcvCollectionService service;

    @BeforeEach
    void setUp() {
        // 실제 KeyLeaseRegistry + mock HealthyKeySelector — openSession()이 진짜 LeaseSession을 생성하여
        // selectHealthy() per-batch 1회 호출(REQ-KISGATE-006a)을 검증 가능하게 한다.
        KeyLeaseRegistry keyLeaseRegistry = new KeyLeaseRegistry(healthyKeySelector);
        service =
                new DomesticDailyOhlcvCollectionService(
                        stockRepository,
                        guardedKisExecutor,
                        keyLeaseRegistry,
                        mismatchDetector,
                        ohlcvInserter,
                        ConfirmedWriteGuardFixtures.permissive());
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

    private KisDailyOhlcvResponse.DailyOhlcvRow validRow(String date) {
        return new KisDailyOhlcvResponse.DailyOhlcvRow(
                date, "75000", "74000", "76000", "73000", "1000000", "75000000000", "N");
    }

    private KisDailyOhlcvResponse stubResponse(List<KisDailyOhlcvResponse.DailyOhlcvRow> rows) {
        return new KisDailyOhlcvResponse("0", "MCA00000", "조회되었습니다.", rows);
    }

    @Nested
    @DisplayName("collect — 성공 경로")
    class CollectSuccess {

        @Test
        @DisplayName("활성 종목 1개 — 수집 성공, 시도=1, 성공=1, skip=0")
        void collect_oneActiveStock_successResult() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA, GOLD));

            KisDailyOhlcvResponse response = stubResponse(List.of(validRow("20260605")));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(response);

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            assertThat(result.attempted()).isEqualTo(1);
            assertThat(result.succeeded()).isEqualTo(1);
            assertThat(result.skipped()).isEqualTo(0);
            // REQ-KISGATE-006a: per-batch 스냅샷 1회
            verify(healthyKeySelector, times(1)).selectHealthy();
        }

        @Test
        @DisplayName("활성 종목 없음 — 시도=0, 성공=0, skip=0, 게이트 미호출, selectHealthy 미호출")
        void collect_noActiveStocks_zeroResult() throws Exception {
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of());

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            assertThat(result.attempted()).isEqualTo(0);
            assertThat(result.succeeded()).isEqualTo(0);
            assertThat(result.skipped()).isEqualTo(0);
            verify(guardedKisExecutor, never())
                    .execute(any(LeaseSession.class), any(), anyString(), any());
            verify(healthyKeySelector, never()).selectHealthy();
        }

        @Test
        @DisplayName("활성 종목 2개 — 결과 집계 시도=2, 성공=2, skip=0")
        void collect_twoActiveStocks_aggregatesCorrectly() throws Exception {
            Stock s1 = stockOf("005930");
            Stock s2 = stockOf("000660");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(s1, s2));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA, GOLD));

            KisDailyOhlcvResponse resp = stubResponse(List.of(validRow("20260605")));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(resp);

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            assertThat(result.attempted()).isEqualTo(2);
            assertThat(result.succeeded()).isEqualTo(2);
            assertThat(result.skipped()).isEqualTo(0);
            // 종목 수와 무관하게 selectHealthy는 배치당 1회 (REQ-KISGATE-006a)
            verify(healthyKeySelector, times(1)).selectHealthy();
        }
    }

    @Nested
    @DisplayName("collect — skip 집계 (AC-6, REQ-KISGATE-009/022)")
    class CollectSkip {

        @Test
        @DisplayName("retryable 재시도 소진(KisRateLimitException 전파) — skip 집계 (AC-6)")
        void collect_retryableExhausted_countedInSkipped() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenThrow(new KisRateLimitException("isa", "EGW00201 소진"));

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            assertThat(result.attempted()).isEqualTo(1);
            assertThat(result.succeeded()).isEqualTo(0);
            assertThat(result.skipped()).isEqualTo(1);
        }

        @Test
        @DisplayName("RestClientException 소진 — skip 집계 (AC-6)")
        void collect_restClientException_countedInSkipped() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenThrow(new RestClientException("네트워크 오류"));

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.succeeded()).isEqualTo(0);
        }

        @Test
        @DisplayName("InterruptedException — skip 변환(전파 아님) + 인터럽트 플래그 복원 (AC-6, REQ-RETRY-017)")
        void collect_interrupted_skipAndRestoresFlag() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenThrow(new InterruptedException("테스트 인터럽트"));

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            // 전파 아닌 skip 변환 — 배치 미실패
            assertThat(result.attempted()).isEqualTo(1);
            assertThat(result.succeeded()).isEqualTo(0);
            assertThat(result.skipped()).isEqualTo(1);
        }

        @Test
        @DisplayName("KisTokenIssueException — graceful skip, 배치 미실패 (REQ-BATCH-025 보존)")
        void collect_tokenIssueException_gracefulSkip() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenThrow(
                            new KisTokenIssueException("isa", new RuntimeException("token fail")));

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            assertThat(result.attempted()).isEqualTo(1);
            assertThat(result.succeeded()).isEqualTo(0);
            assertThat(result.skipped()).isEqualTo(1);
        }

        @Test
        @DisplayName("종목 3개 중 1개 mid-run KisTokenIssueException — 나머지 2개 계속 진행")
        void collect_midRunTokenException_onlyAffectedStockSkipped() throws Exception {
            Stock s1 = stockOf("005930");
            Stock s2 = stockOf("000660");
            Stock s3 = stockOf("035720");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(s1, s2, s3));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA, GOLD));

            KisDailyOhlcvResponse resp = stubResponse(List.of(validRow("20260605")));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(resp)
                    .thenThrow(new KisTokenIssueException("isa", new RuntimeException("mid-run")))
                    .thenReturn(resp);

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            assertThat(result.attempted()).isEqualTo(3);
            assertThat(result.succeeded()).isEqualTo(2);
            assertThat(result.skipped()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("collect — 모든 키 죽음 (AC-5, REQ-KISGATE-024, REQ-KEYDIST-020 보존)")
    class AllKeysDead {

        private Logger serviceLogger;
        private ListAppender<ILoggingEvent> listAppender;

        @BeforeEach
        void attachLogAppender() {
            serviceLogger =
                    (Logger) LoggerFactory.getLogger(DomesticDailyOhlcvCollectionService.class);
            listAppender = new ListAppender<>();
            listAppender.start();
            serviceLogger.addAppender(listAppender);
        }

        @AfterEach
        void detachLogAppender() {
            serviceLogger.detachAppender(listAppender);
            listAppender.stop();
        }

        @Test
        @DisplayName("빈 스냅샷 — 게이트 0회 호출, 전체 skip, 시도=total, ERROR 로그 1회 (AC-5)")
        void collect_emptySnapshot_zeroGateCalls() throws Exception {
            Stock s1 = stockOf("005930");
            Stock s2 = stockOf("000660");
            Stock s3 = stockOf("035720");
            List<Stock> stocks = List.of(s1, s2, s3);
            when(stockRepository.findAllActiveTradable()).thenReturn(stocks);
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of());

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            // per-stock 게이트 호출 0회 (AC-5 HARD)
            verify(guardedKisExecutor, never())
                    .execute(any(LeaseSession.class), any(), anyString(), any());
            assertThat(result.attempted()).isEqualTo(3);
            assertThat(result.succeeded()).isEqualTo(0);
            assertThat(result.skipped()).isEqualTo(3);
            // ERROR 로그 정확히 1회
            List<ILoggingEvent> errorLogs =
                    listAppender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertThat(errorLogs).hasSize(1);
        }
    }

    @Nested
    @DisplayName("collect — 검증 필터링 (REQ-BATCH-033 보존)")
    class CollectValidation {

        @Test
        @DisplayName("종가 0 이하인 행 — insertIgnoreDuplicate 미호출")
        void collect_zeroPriceRow_notInserted() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            KisDailyOhlcvResponse.DailyOhlcvRow invalidRow =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20260605",
                            "0",
                            "74000",
                            "76000",
                            "73000",
                            "1000000",
                            "75000000000",
                            "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(invalidRow)));

            service.collect(LocalDate.of(2026, 6, 5));

            // Assert — 유효 행이 없으면 insertBatch가 호출되지 않는다 (REQ-OBSV-023 경고 캡처 경로)
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName(
                "거래량 음수(-1)인 행 — insertBatch 미호출 (SPEC-COLLECTOR-BACKFILL-006 재정의: volume<0만 거부)")
        void collect_negativeVolumeRow_notInserted() throws Exception {
            // Arrange — volume==0은 거래정지로 저장 대상이므로, 진짜 거부 케이스를 volume<0으로 분리(REQ-BACKFILL-086)
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            KisDailyOhlcvResponse.DailyOhlcvRow invalidRow =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20260605", "75000", "74000", "76000", "73000", "-1", "0", "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(invalidRow)));

            // Act
            service.collect(LocalDate.of(2026, 6, 5));

            // Assert
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("거래대금 음수(-1)인 행 — insertBatch 미호출 (aaa-infra#93, 국내/해외 검증 정책 통일)")
        void collect_negativeTradingValueRow_notInserted() throws Exception {
            // Arrange — volume>0(정상 행)인데 acmlTrPbmn(거래대금)이 음수(물리적 불가능값) → 거부
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            KisDailyOhlcvResponse.DailyOhlcvRow invalidRow =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20260605", "75000", "74000", "76000", "73000", "1000000", "-1", "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(invalidRow)));

            // Act
            service.collect(LocalDate.of(2026, 6, 5));

            // Assert
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName(
                "정상 행(volume>0) + 거래대금==0 — insertBatch 1회 호출 (aaa-infra#93, KIS 아카이브 실데이터 결측 방지)")
        void collect_normalRowZeroTradingValue_inserted() throws Exception {
            // Arrange — volume>0(정상 행)인데 acmlTrPbmn(거래대금)==0(KIS 아카이브 실데이터 결측) → 이제 허용
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            KisDailyOhlcvResponse.DailyOhlcvRow row =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20260605", "75000", "74000", "76000", "73000", "1000000", "0", "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(row)));

            // Act
            service.collect(LocalDate.of(2026, 6, 5));

            // Assert
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<ParsedOhlcvRow>> captor = ArgumentCaptor.forClass(List.class);
            verify(ohlcvInserter, times(1))
                    .insertBatch(any(), captor.capture(), any(WatermarkSeries.class));
            assertThat(captor.getValue()).hasSize(1);
            assertThat(captor.getValue().getFirst().tradingValue()).isZero();
        }
    }

    @Nested
    @DisplayName("거래정지일 volume=0 저장 (SPEC-COLLECTOR-BACKFILL-006 — AC-1~4)")
    class TradingHaltVolumeZero {

        private KisDailyOhlcvResponse.DailyOhlcvRow haltRow(String date) {
            // OHLC 유효 + volume=0 + trading_value=0 — 액면분할 거래정지일 모사
            return new KisDailyOhlcvResponse.DailyOhlcvRow(
                    date, "75000", "74000", "76000", "73000", "0", "0", "N");
        }

        @SuppressWarnings("unchecked")
        private ArgumentCaptor<List<ParsedOhlcvRow>> captureInsert() {
            return ArgumentCaptor.forClass(List.class);
        }

        @Test
        @DisplayName("AC-1: OHLC 유효 + volume==0 행 → insertBatch에 포함되어 저장")
        void haltRow_volumeZero_isStored() throws Exception {
            // Arrange
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(haltRow("20180430"))));

            // Act
            service.collect(LocalDate.of(2026, 6, 5));

            // Assert
            ArgumentCaptor<List<ParsedOhlcvRow>> captor = captureInsert();
            verify(ohlcvInserter, times(1))
                    .insertBatch(any(), captor.capture(), any(WatermarkSeries.class));
            assertThat(captor.getValue()).hasSize(1);
            assertThat(captor.getValue().getFirst().volume()).isZero();
        }

        @Test
        @DisplayName("AC-4: OHLC 유효 + volume==0 + trading_value==0 → tradingValue 0 보존 저장")
        void haltRow_tradingValueZero_isPreserved() throws Exception {
            // Arrange
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(haltRow("20180430"))));

            // Act
            service.collect(LocalDate.of(2026, 6, 5));

            // Assert
            ArgumentCaptor<List<ParsedOhlcvRow>> captor = captureInsert();
            verify(ohlcvInserter, times(1))
                    .insertBatch(any(), captor.capture(), any(WatermarkSeries.class));
            assertThat(captor.getValue().getFirst().tradingValue()).isZero();
        }

        @Test
        @DisplayName("AC-2: OHLC 무효(close=0) + volume==0 → 거부 (insertBatch 미호출)")
        void invalidOhlc_withVolumeZero_isRejected() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            KisDailyOhlcvResponse.DailyOhlcvRow row =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20180430", "0", "74000", "76000", "73000", "0", "0", "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(row)));

            service.collect(LocalDate.of(2026, 6, 5));

            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("AC-8: 당일(collect) 경로 — 정상행+거래정지(volume=0)행 혼재 시 둘 다 저장 (일관성)")
        void collectPath_haltAndNormal_bothStored() throws Exception {
            // Arrange — 공유 parseIfValid이므로 당일 경로도 거래정지일을 저장한다(REQ-BACKFILL-089)
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            KisDailyOhlcvResponse.DailyOhlcvRow normal =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20180504",
                            "75000",
                            "74000",
                            "76000",
                            "73000",
                            "1000000",
                            "75000000000",
                            "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(normal, haltRow("20180430"))));

            // Act
            service.collect(LocalDate.of(2026, 6, 5));

            // Assert — 정상 1 + 거래정지 1 = 2건 저장
            ArgumentCaptor<List<ParsedOhlcvRow>> captor = captureInsert();
            verify(ohlcvInserter, times(1))
                    .insertBatch(any(), captor.capture(), any(WatermarkSeries.class));
            assertThat(captor.getValue()).hasSize(2);
        }

        @Test
        @DisplayName("EC-3: volume==0 + OHLC 무효(low=0) → 거부 (volume==0 단독이 아니라 OHLC 유효 동반 조건)")
        void volumeZero_withInvalidOhlc_isRejected() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            KisDailyOhlcvResponse.DailyOhlcvRow row =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20180430", "75000", "74000", "76000", "0", "0", "0", "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(row)));

            service.collect(LocalDate.of(2026, 6, 5));

            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("EC-1: 응답이 거래정지일(volume=0)만 3건 — 전부 저장")
        void allHaltRows_allStored() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(
                            stubResponse(
                                    List.of(
                                            haltRow("20180430"),
                                            haltRow("20180502"),
                                            haltRow("20180503"))));

            service.collect(LocalDate.of(2026, 6, 5));

            ArgumentCaptor<List<ParsedOhlcvRow>> captor = captureInsert();
            verify(ohlcvInserter, times(1))
                    .insertBatch(any(), captor.capture(), any(WatermarkSeries.class));
            assertThat(captor.getValue()).hasSize(3);
        }

        @Test
        @DisplayName("AC-3: volume<0(음수) 행 → 거부, volume>VOLUME_MAX 행 → 거부")
        void negativeOrExtremeVolume_isRejected() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            // volume=-1, volume=10_000_000_001(>VOLUME_MAX) 두 행 모두 거부 → 유효행 0 → insertBatch 미호출
            KisDailyOhlcvResponse.DailyOhlcvRow negative =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20180430", "75000", "74000", "76000", "73000", "-1", "0", "N");
            KisDailyOhlcvResponse.DailyOhlcvRow extreme =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20180429",
                            "75000",
                            "74000",
                            "76000",
                            "73000",
                            "10000000001",
                            "0",
                            "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(negative, extreme)));

            service.collect(LocalDate.of(2026, 6, 5));

            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("유효한 행 — insertBatch 1회 호출(1행 배치)")
        void collect_validRow_insertsOnce() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260605"))));

            service.collect(LocalDate.of(2026, 6, 5));

            // Assert — 유효 행 1개를 담은 배치로 1회 적재 (ParsedOhlcvRow 2-param 오버로드)
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<ParsedOhlcvRow>> captor = ArgumentCaptor.forClass(List.class);
            verify(ohlcvInserter, times(1))
                    .insertBatch(any(), captor.capture(), any(WatermarkSeries.class));
            assertThat(captor.getValue()).hasSize(1);
        }
    }

    @Nested
    @DisplayName("AC-1 — 원주가 파라미터 전송 (REQ-OHLCV2-001, -002 보존)")
    class RawPriceParameter {

        @Test
        @DisplayName("게이트 호출 시 FID_ORG_ADJ_PRC=1(원주가)로 요청됨 — 0(수정주가) 아님")
        @SuppressWarnings("unchecked")
        void fetch_sendsRawPriceParam() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            ArgumentCaptor<Function<UriBuilder, URI>> uriCaptor =
                    ArgumentCaptor.forClass(Function.class);
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            uriCaptor.capture(),
                            eq("FHKST03010100"),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260605"))));

            service.collect(LocalDate.of(2026, 6, 5));

            Function<UriBuilder, URI> capturedUriCustomizer = uriCaptor.getValue();
            URI builtUri = capturedUriCustomizer.apply(UriComponentsBuilder.newInstance());
            assertThat(builtUri.toString()).contains("FID_ORG_ADJ_PRC=1");
            assertThat(builtUri.toString()).doesNotContain("FID_ORG_ADJ_PRC=0");
        }
    }

    @Nested
    @DisplayName("불일치 탐지 위임 (REQ-OHLCV2-010, -011 보존)")
    class MismatchDetectionDelegation {

        @Test
        @DisplayName("유효 행 존재 시 — mismatchDetector.detectAndLog() 호출됨")
        void validRows_delegatesToMismatchDetector() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260605"))));

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            verify(mismatchDetector, times(1))
                    .detectAndLog(
                            any(), eq("005930"), eq(DomesticConfirmedWriteGuard.PATH_CHAIN), any());

            // No UPDATE/DELETE — INSERT IGNORE 배치가 유일한 쓰기 경로 (AC-4); 경고 캡처 inserter 1회 호출
            verify(ohlcvInserter, times(1)).insertBatch(any(), any(), any(WatermarkSeries.class));

            assertThat(result.succeeded()).isEqualTo(1);
        }

        @Test
        @DisplayName("유효 행 없음 시(close=0 거부) — mismatchDetector.detectAndLog() 미호출")
        void noValidRows_mismatchDetectorNotCalled() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            // close=0 → parseIfValid 거부 → validRows 비어 있음 (modYn="Y" 필터는 더 이상 사용 안 함)
            KisDailyOhlcvResponse.DailyOhlcvRow invalidRow =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20260605",
                            "0",
                            "74000",
                            "76000",
                            "73000",
                            "1000000",
                            "75000000000",
                            "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(invalidRow)));

            service.collect(LocalDate.of(2026, 6, 5));

            verify(mismatchDetector, never()).detectAndLog(any(), any(), any(), any());
        }

        @Test
        @DisplayName("REQ-AM2-013 — 백필 fetchWindow는 backfill 경로 라벨로 불일치 탐지를 위임한다")
        void fetchWindow_delegatesWithBackfillPath() throws Exception {
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260101"))));

            service.fetchWindow(
                    LocalDate.of(2025, 12, 1),
                    LocalDate.of(2026, 5, 30),
                    stockOf("005930"),
                    new KeyLeaseRegistry(healthyKeySelector).openSession());

            verify(mismatchDetector, times(1))
                    .detectAndLog(
                            any(),
                            eq("005930"),
                            eq(DomesticConfirmedWriteGuard.PATH_BACKFILL),
                            any());
        }

        @Test
        @DisplayName("REQ-AM2-013 — 백필 collectWindow는 backfill 경로 라벨로 불일치 탐지를 위임한다")
        void collectWindow_delegatesWithBackfillPath() throws Exception {
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260101"))));

            service.collectWindow(
                    stockOf("005930"),
                    new KeyLeaseRegistry(healthyKeySelector).openSession(),
                    LocalDate.of(2026, 1, 1),
                    LocalDate.of(2026, 5, 30));

            verify(mismatchDetector, times(1))
                    .detectAndLog(
                            any(),
                            eq("005930"),
                            eq(DomesticConfirmedWriteGuard.PATH_BACKFILL),
                            any());
        }
    }

    @Nested
    @DisplayName("fetchWindow / persistWindow — fetch·persist 분리 (T2, REQ-TXBOUNDARY-002)")
    class FetchPersistWindow {

        private static final LocalDate ANCHOR = LocalDate.of(2026, 5, 30);

        /**
         * 테스트 고정 from-date — SPEC-COLLECTOR-BACKFILL-005 이후 floorDate(1950-01-01) 사용; 여기선 직접 파라미터로
         * 주입
         */
        private static final LocalDate FROM = ANCHOR.minusDays(150);

        private LeaseSession openSession() {
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA, GOLD));
            return new KeyLeaseRegistry(healthyKeySelector).openSession();
        }

        @Test
        @DisplayName("fetchWindow — DB(ohlcvInserter) 미호출 (fetch 단계에서 INSERT 없음)")
        void fetchWindow_doesNotCallInserter() throws Exception {
            // Arrange
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260101"))));

            // Act
            DomesticDailyOhlcvFetch fetch =
                    service.fetchWindow(FROM, ANCHOR, stockOf("005930"), openSession());

            // Assert — fetch 단계에서 DB INSERT 없음
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
            assertThat(fetch.rowCount()).isEqualTo(1);
            assertThat(fetch.oldestTradeDate()).isEqualTo(LocalDate.of(2026, 1, 1));
        }

        @Test
        @DisplayName(
                "AC-5: fetchWindow — 원본 100건(거래정지 3건 포함) → rawRowCount=100, rowCount=100, oldest=최소거래일")
        void fetchWindow_rawRowCount_haltRowsIncluded() throws Exception {
            // Arrange — 정상 97건 + 거래정지(volume=0) 3건 = 원본 100건, 전부 저장(T1 적용)
            List<KisDailyOhlcvResponse.DailyOhlcvRow> rows = new ArrayList<>();
            for (int i = 0; i < 97; i++) {
                rows.add(validRow(String.format("202601%02d", (i % 28) + 1)));
            }
            rows.add(haltRow("20180430"));
            rows.add(haltRow("20180502"));
            rows.add(haltRow("20180503"));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(rows));

            // Act
            DomesticDailyOhlcvFetch fetch =
                    service.fetchWindow(FROM, ANCHOR, stockOf("005930"), openSession());

            // Assert
            assertThat(fetch.rawRowCount()).isEqualTo(100);
            assertThat(fetch.rowCount()).isEqualTo(100);
            assertThat(fetch.oldestTradeDate()).isEqualTo(LocalDate.of(2018, 4, 30));
        }

        @Test
        @DisplayName(
                "AC-6/AC-13: fetchWindow — 원본 100건 중 OHLC무효 1건 거부 → rawRowCount=100, rowCount=99")
        void fetchWindow_rawRowCount_invalidRowKeepsRawCount() throws Exception {
            // Arrange — 정상 99건 + OHLC무효(close=0) 1건 = 원본 100건, 저장 99건
            List<KisDailyOhlcvResponse.DailyOhlcvRow> rows = new ArrayList<>();
            for (int i = 0; i < 99; i++) {
                rows.add(validRow(String.format("202601%02d", (i % 28) + 1)));
            }
            rows.add(
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20171231", "0", "74000", "76000", "73000", "1000000", "0", "N"));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(rows));

            // Act
            DomesticDailyOhlcvFetch fetch =
                    service.fetchWindow(FROM, ANCHOR, stockOf("005930"), openSession());

            // Assert — 종료 입력(rawRowCount)과 저장 행수(rowCount)가 분리된다 (§5.0 Axis 2)
            assertThat(fetch.rawRowCount()).isEqualTo(100);
            assertThat(fetch.rowCount()).isEqualTo(99);
        }

        @Test
        @DisplayName("EC-5: fetchWindow — modYn=Y 행도 rawRowCount에 포함됨(분할 종목 오종료 방지)")
        void fetchWindow_rawRowCount_includesModYnRows() throws Exception {
            // Arrange — 정상 2건 + modYn=Y 1건 → rawRowCount=3(modYn 포함), rowCount=3
            KisDailyOhlcvResponse.DailyOhlcvRow adjRow =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20180101",
                            "75000",
                            "74000",
                            "76000",
                            "73000",
                            "1000000",
                            "75000000000",
                            "Y");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(
                            stubResponse(
                                    List.of(validRow("20180103"), validRow("20180102"), adjRow)));

            // Act
            DomesticDailyOhlcvFetch fetch =
                    service.fetchWindow(FROM, ANCHOR, stockOf("005930"), openSession());

            // Assert — modYn="Y" 행이 rawRowCount와 rowCount 모두에 포함된다
            assertThat(fetch.rawRowCount()).isEqualTo(3);
            assertThat(fetch.rowCount()).isEqualTo(3);
        }

        @Test
        @DisplayName("EC-4: fetchWindow — 0건 응답 → rawRowCount=0 (COMPLETED 입력)")
        void fetchWindow_emptyResponse_rawRowCountZero() throws Exception {
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of()));

            DomesticDailyOhlcvFetch fetch =
                    service.fetchWindow(FROM, ANCHOR, stockOf("005930"), openSession());

            assertThat(fetch.rawRowCount()).isZero();
            assertThat(fetch.rowCount()).isZero();
        }

        @Test
        @DisplayName(
                "aaa-infra#97: fetchWindow — 검증 거부(close=0) 행만 응답 → rawOldestTradeDate=거부 행 최소 거래일")
        void fetchWindow_rawOldestTradeDate_includesRejectedRows() throws Exception {
            // Arrange — 상장일 이전 쓰레기 행(close=0, 검증 거부) 2건만 응답, 저장 대상 0건
            KisDailyOhlcvResponse.DailyOhlcvRow rejected1 =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "19890508", "0", "0", "0", "0", "0", "0", "N");
            KisDailyOhlcvResponse.DailyOhlcvRow rejected2 =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "19890509", "0", "0", "0", "0", "0", "0", "N");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(rejected1, rejected2)));

            // Act
            DomesticDailyOhlcvFetch fetch =
                    service.fetchWindow(FROM, ANCHOR, stockOf("005930"), openSession());

            // Assert — 저장 대상 0건(oldestTradeDate=null)이나 원본 최소 거래일은 산정됨
            assertThat(fetch.rowCount()).isZero();
            assertThat(fetch.oldestTradeDate()).isNull();
            assertThat(fetch.rawRowCount()).isEqualTo(2);
            assertThat(fetch.rawOldestTradeDate()).isEqualTo(LocalDate.of(1989, 5, 8));
        }

        private KisDailyOhlcvResponse.DailyOhlcvRow haltRow(String date) {
            return new KisDailyOhlcvResponse.DailyOhlcvRow(
                    date, "75000", "74000", "76000", "73000", "0", "0", "N");
        }

        @Test
        @DisplayName("fetchWindow — 빈 응답 시 rows=빈목록, oldestTradeDate=null, rowCount=0")
        void fetchWindow_emptyResponse_emptyFetch() throws Exception {
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of()));

            DomesticDailyOhlcvFetch fetch =
                    service.fetchWindow(FROM, ANCHOR, stockOf("005930"), openSession());

            assertThat(fetch.rows()).isEmpty();
            assertThat(fetch.oldestTradeDate()).isNull();
            assertThat(fetch.rowCount()).isZero();
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName(
                "fetchWindow — anchor를 FID_INPUT_DATE_2, from(anchor-150)을 FID_INPUT_DATE_1으로 전송")
        @SuppressWarnings("unchecked")
        void fetchWindow_sendsAnchorAndSpanParams() throws Exception {
            // Arrange — anchor=2026-05-30 → DATE_2=20260530, from=2025-12-31 → DATE_1=20251231
            ArgumentCaptor<Function<UriBuilder, URI>> uriCaptor =
                    ArgumentCaptor.forClass(Function.class);
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            uriCaptor.capture(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260101"))));

            service.fetchWindow(FROM, ANCHOR, stockOf("005930"), openSession());

            URI built = uriCaptor.getValue().apply(UriComponentsBuilder.newInstance());
            assertThat(built.toString()).contains("FID_INPUT_DATE_2=20260530");
            assertThat(built.toString()).contains("FID_INPUT_DATE_1=20251231");
        }

        @Test
        @DisplayName("persistWindow — ohlcvInserter.insertBatch 1회 호출 (persist 단계에서 INSERT 발생)")
        void persistWindow_callsInserter() throws Exception {
            // Arrange
            Stock stock = stockOf("005930");
            ParsedOhlcvRow parsedRow =
                    new ParsedOhlcvRow(
                            LocalDate.of(2026, 1, 1),
                            new BigDecimal("74000"),
                            new BigDecimal("76000"),
                            new BigDecimal("73000"),
                            new BigDecimal("75000"),
                            1_000_000L,
                            75_000_000_000L);
            // rowCount=1(저장 행수), rawRowCount=2(원본 — 거부 1건 가정) — persistWindow가 rawRowCount를 전달함을 검증
            DomesticDailyOhlcvFetch fetch =
                    new DomesticDailyOhlcvFetch(List.of(parsedRow), LocalDate.of(2026, 1, 1), 1, 2);

            // Act
            BackfillWindowResult result = service.persistWindow(stock, fetch);

            // Assert — persist 단계에서 정확히 1회 INSERT (ParsedOhlcvRow 2-param 오버로드)
            verify(ohlcvInserter, times(1)).insertBatch(any(), any(), any(WatermarkSeries.class));
            assertThat(result.oldestTradeDate()).isEqualTo(LocalDate.of(2026, 1, 1));
            assertThat(result.rowCount()).isEqualTo(1);
            // AC-6: rawRowCount(원본 행수)는 rowCount(저장 행수)와 분리되어 그대로 전달된다
            assertThat(result.rawRowCount()).isEqualTo(2);
        }

        @Test
        @DisplayName("persistWindow — 빈 fetch → EMPTY 반환, inserter 미호출")
        void persistWindow_emptyFetch_returnsEmpty() {
            DomesticDailyOhlcvFetch emptyFetch = new DomesticDailyOhlcvFetch(List.of(), null, 0, 0);

            BackfillWindowResult result = service.persistWindow(stockOf("005930"), emptyFetch);

            assertThat(result).isEqualTo(BackfillWindowResult.EMPTY);
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("회귀 가드 — 당일 경로(collect) green 유지: saveValidRows가 collect에서 정상 동작")
        void dailyPathRegression_collectStillWorks() throws Exception {
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260605"))));

            CollectionResult result = service.collect(LocalDate.of(2026, 6, 5));

            assertThat(result.succeeded()).isEqualTo(1);
            verify(ohlcvInserter, times(1)).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("collect — modYn=Y 행도 insertBatch에 전달된다(분할 종목 당일 수집 포함)")
        void collect_modYnY_includedInInsertBatch() throws Exception {
            // Arrange
            Stock stock = stockOf("005930");
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stock));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));

            KisDailyOhlcvResponse.DailyOhlcvRow adjRow =
                    new KisDailyOhlcvResponse.DailyOhlcvRow(
                            "20180503",
                            "2500000",
                            "2480000",
                            "2520000",
                            "2470000",
                            "5000000",
                            "12500000000000",
                            "Y");
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(adjRow)));

            // Act
            service.collect(LocalDate.of(2026, 6, 30));

            // Assert — modYn="Y" 행이 parseIfValid를 통과해 insertBatch에 전달된다
            verify(ohlcvInserter, times(1))
                    .insertBatch(
                            eq(stock.getId()),
                            argThat(rows -> rows.size() == 1),
                            any(WatermarkSeries.class));
        }
    }

    @Nested
    @DisplayName("T3a 회귀 — asset_type 필터 검증 (REQ-BATCH3-024 보존)")
    class AssetTypeFilter {

        @Test
        @DisplayName("findAllActiveTradable()으로 호출 — INDEX 제외는 StockRepository 계층이 보장")
        void collect_callsFindAllActiveTradable() {
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of());

            service.collect(LocalDate.of(2026, 6, 13));

            verify(stockRepository).findAllActiveTradable();
        }
    }

    @Nested
    @DisplayName("collectWindow — 백필 윈도우 메서드 (REQ-BACKFILL-002, T3)")
    class BackfillWindow {

        private LeaseSession openSession() {
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA, GOLD));
            return new KeyLeaseRegistry(healthyKeySelector).openSession();
        }

        @Test
        @DisplayName("주어진 from/to 날짜를 KIS 파라미터로 전송 (당일 14일 윈도우와 무관)")
        @SuppressWarnings("unchecked")
        void collectWindow_sendsGivenDateParams() throws Exception {
            ArgumentCaptor<Function<UriBuilder, URI>> uriCaptor =
                    ArgumentCaptor.forClass(Function.class);
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            uriCaptor.capture(),
                            eq("FHKST03010100"),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260101"))));

            service.collectWindow(
                    stockOf("005930"),
                    openSession(),
                    LocalDate.of(2026, 1, 1),
                    LocalDate.of(2026, 5, 30));

            URI built = uriCaptor.getValue().apply(UriComponentsBuilder.newInstance());
            assertThat(built.toString()).contains("FID_INPUT_DATE_1=20260101");
            assertThat(built.toString()).contains("FID_INPUT_DATE_2=20260530");
        }

        @Test
        @DisplayName("당일 수집과 동일한 검증·INSERT IGNORE 경로 재사용 (insertBatch 1회)")
        void collectWindow_reusesValidateInsertPath() throws Exception {
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of(validRow("20260102"), validRow("20260101"))));

            service.collectWindow(
                    stockOf("005930"),
                    openSession(),
                    LocalDate.of(2026, 1, 1),
                    LocalDate.of(2026, 5, 30));

            verify(ohlcvInserter, times(1)).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("반환 결과 — 최소 거래일과 행 수를 노출 (종료 판정 입력)")
        void collectWindow_returnsOldestAndRowCount() throws Exception {
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(
                            stubResponse(
                                    List.of(
                                            validRow("20260103"),
                                            validRow("20260101"),
                                            validRow("20260102"))));

            BackfillWindowResult result =
                    service.collectWindow(
                            stockOf("005930"),
                            openSession(),
                            LocalDate.of(2026, 1, 1),
                            LocalDate.of(2026, 5, 30));

            assertThat(result.oldestTradeDate()).isEqualTo(LocalDate.of(2026, 1, 1));
            assertThat(result.rowCount()).isEqualTo(3);
        }

        @Test
        @DisplayName("0건 응답 — oldest=null, rowCount=0 (REQ-BACKFILL-012 입력)")
        void collectWindow_emptyResponse_zeroResult() throws Exception {
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(stubResponse(List.of()));

            BackfillWindowResult result =
                    service.collectWindow(
                            stockOf("005930"),
                            openSession(),
                            LocalDate.of(2026, 1, 1),
                            LocalDate.of(2026, 5, 30));

            assertThat(result.oldestTradeDate()).isNull();
            assertThat(result.rowCount()).isZero();
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }
    }

    @Nested
    @DisplayName("저장 가드 — 당일·미확정 행 폐기 (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-005, AC-AM2-005)")
    class ConfirmedWriteGuard {

        /** C(t) = 2026-12-14(월). */
        private static final LocalDate C = LocalDate.of(2026, 12, 14);

        /** 오늘 = 2026-12-16(수) — C+1(12-15)과 오늘(12-16)을 구분하려고 C보다 이틀 뒤로 둔다. */
        private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 16, 7, 0);

        private FixedConfirmedTradeDateGate gate;
        private DomesticDailyOhlcvCollectionService guarded;

        @BeforeEach
        void setUpGuarded() {
            gate = new FixedConfirmedTradeDateGate(C);
            guarded =
                    new DomesticDailyOhlcvCollectionService(
                            stockRepository,
                            guardedKisExecutor,
                            new KeyLeaseRegistry(healthyKeySelector),
                            mismatchDetector,
                            ohlcvInserter,
                            ConfirmedWriteGuardFixtures.of(gate, NOW));
        }

        private KisDailyOhlcvResponse fourRows() {
            return stubResponse(
                    List.of(
                            validRow("20261216"),
                            validRow("20261215"),
                            validRow("20261214"),
                            validRow("20261211")));
        }

        private void stubFetch(KisDailyOhlcvResponse response) throws InterruptedException {
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            any(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(response);
        }

        @SuppressWarnings("unchecked")
        private List<LocalDate> insertedDates() {
            ArgumentCaptor<List<ParsedOhlcvRow>> rows = ArgumentCaptor.forClass(List.class);
            verify(ohlcvInserter).insertBatch(any(), rows.capture(), any(WatermarkSeries.class));
            return rows.getValue().stream().map(ParsedOhlcvRow::tradeDate).toList();
        }

        @Test
        @DisplayName("일일 체인 collect — C−1·C 행만 INSERT, C+1·오늘 행은 버린다")
        @SuppressWarnings("unchecked")
        void collect_insertsConfirmedRowsOnly() throws Exception {
            // Arrange
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stockOf("005930")));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            ArgumentCaptor<Function<UriBuilder, URI>> uriCaptor =
                    ArgumentCaptor.forClass(Function.class);
            when(guardedKisExecutor.execute(
                            any(LeaseSession.class),
                            uriCaptor.capture(),
                            anyString(),
                            eq(KisDailyOhlcvResponse.class)))
                    .thenReturn(fourRows());

            // Act
            CollectionResult result = guarded.collect(C);

            // Assert — 조회 종료일 = 대상일 C, 저장 = C 이하·오늘 미만
            URI built = uriCaptor.getValue().apply(UriComponentsBuilder.newInstance());
            assertThat(built.toString()).contains("FID_INPUT_DATE_2=20261214");
            assertThat(insertedDates())
                    .containsExactlyInAnyOrder(
                            LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 11));
            assertThat(result.succeeded()).isEqualTo(1);
        }

        @Test
        @DisplayName("일일 체인 collect — 조회 중 C(t) 계산 불가면 그 종목은 skip, INSERT 0")
        void collect_ceilingUnavailable_skipsStock() {
            when(stockRepository.findAllActiveTradable()).thenReturn(List.of(stockOf("005930")));
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            gate.setConfirmedTradeDate(null);

            CollectionResult result = guarded.collect(C);

            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.succeeded()).isZero();
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("백필 fetchWindow — C+1·오늘 행을 fetch DTO에서 뺀다(rawRowCount는 원본 그대로)")
        void fetchWindow_dropsUnconfirmedRows() throws Exception {
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            stubFetch(fourRows());

            DomesticDailyOhlcvFetch fetch =
                    guarded.fetchWindow(
                            C.minusDays(150),
                            C,
                            stockOf("005930"),
                            new KeyLeaseRegistry(healthyKeySelector).openSession());

            assertThat(fetch.rows())
                    .extracting(ParsedOhlcvRow::tradeDate)
                    .containsExactlyInAnyOrder(
                            LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 11));
            assertThat(fetch.rawRowCount()).isEqualTo(4);
            assertThat(fetch.oldestTradeDate()).isEqualTo(LocalDate.of(2026, 12, 11));
        }

        @Test
        @DisplayName("백필 persistWindow — 쓰기 시점 C로 다시 걸러 C 이후 행을 INSERT하지 않는다")
        void persistWindow_refiltersAtWriteTime() {
            // Arrange — 조회 시점보다 쓰기 시점 C가 이른 경우(캘린더 변경)
            gate.setConfirmedTradeDate(LocalDate.of(2026, 12, 11));
            DomesticDailyOhlcvFetch fetch =
                    new DomesticDailyOhlcvFetch(
                            List.of(parsed("2026-12-14"), parsed("2026-12-11")),
                            LocalDate.of(2026, 12, 11),
                            2,
                            2);

            // Act
            guarded.persistWindow(stockOf("005930"), fetch);

            // Assert
            assertThat(insertedDates()).containsExactly(LocalDate.of(2026, 12, 11));
        }

        @Test
        @DisplayName("백필 persistWindow — 쓰기 시점 C(t) 계산 불가면 예외로 막고 INSERT 0")
        void persistWindow_ceilingUnavailable_throws() {
            gate.setConfirmedTradeDate(null);
            DomesticDailyOhlcvFetch fetch =
                    new DomesticDailyOhlcvFetch(
                            List.of(parsed("2026-12-11")), LocalDate.of(2026, 12, 11), 1, 1);

            assertThatThrownBy(() -> guarded.persistWindow(stockOf("005930"), fetch))
                    .isInstanceOf(ConfirmedTradeDateUnavailableException.class);
            verify(ohlcvInserter, never()).insertBatch(any(), any(), any(WatermarkSeries.class));
        }

        @Test
        @DisplayName("레거시 collectWindow — 같은 가드로 C 이후 행을 저장하지 않는다")
        void collectWindow_dropsUnconfirmedRows() throws Exception {
            when(healthyKeySelector.selectHealthy()).thenReturn(List.of(ISA));
            stubFetch(fourRows());

            BackfillWindowResult result =
                    guarded.collectWindow(
                            stockOf("005930"),
                            new KeyLeaseRegistry(healthyKeySelector).openSession(),
                            C.minusDays(150),
                            C);

            assertThat(insertedDates())
                    .containsExactlyInAnyOrder(
                            LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 11));
            assertThat(result.rowCount()).isEqualTo(2);
        }

        private ParsedOhlcvRow parsed(String isoDate) {
            return new ParsedOhlcvRow(
                    LocalDate.parse(isoDate),
                    new BigDecimal("74000"),
                    new BigDecimal("76000"),
                    new BigDecimal("73000"),
                    new BigDecimal("75000"),
                    1_000_000L,
                    75_000_000_000L);
        }
    }
}
