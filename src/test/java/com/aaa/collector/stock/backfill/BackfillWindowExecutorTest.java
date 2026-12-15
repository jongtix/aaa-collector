package com.aaa.collector.stock.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.aaa.collector.backfill.BackfillMetrics;
import com.aaa.collector.backfill.BackfillProperties;
import com.aaa.collector.backfill.BackfillStatus;
import com.aaa.collector.backfill.BackfillStatusRepository;
import com.aaa.collector.backfill.BackfillStatusType;
import com.aaa.collector.backfill.BackfillTerminationPolicy;
import com.aaa.collector.backfill.BackfillWindowAdvancer;
import com.aaa.collector.backfill.BackfillWindowResult;
import com.aaa.collector.backfill.TerminationDecision;
import com.aaa.collector.common.gate.ConfirmedTradeDateUnavailableException;
import com.aaa.collector.common.gate.ConfirmedWriteGuardFixtures;
import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.common.gate.FixedConfirmedTradeDateGate;
import com.aaa.collector.kis.gate.KeyLeaseRegistry.LeaseSession;
import com.aaa.collector.kis.websocket.KisMarketSchedule;
import com.aaa.collector.market.calendar.MarketCalendarRepository;
import com.aaa.collector.market.session.MarketSessionGate;
import com.aaa.collector.stock.DividendBackfillFetch;
import com.aaa.collector.stock.DividendScheduleCollectionService;
import com.aaa.collector.stock.RevSplitBackfillCapSaturatedException;
import com.aaa.collector.stock.RevSplitBackfillFetch;
import com.aaa.collector.stock.RevSplitCollectionService;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.daily.DomesticDailyOhlcvCollectionService;
import com.aaa.collector.stock.daily.DomesticDailyOhlcvFetch;
import com.aaa.collector.stock.daily.OverseasDailyOhlcvCollectionService;
import com.aaa.collector.stock.enums.AssetType;
import com.aaa.collector.stock.enums.Market;
import com.aaa.collector.stock.rights.OverseasDividendBackfillFetch;
import com.aaa.collector.stock.rights.OverseasDividendBackfillPrefetchFailedException;
import com.aaa.collector.stock.rights.OverseasDividendBackfillService;
import com.aaa.collector.stock.rights.OverseasSplitBackfillFetch;
import com.aaa.collector.stock.rights.OverseasSplitCollectionService;
import com.aaa.collector.stock.supply.CreditBalanceCollectionService;
import com.aaa.collector.stock.supply.CreditBalanceFetch;
import com.aaa.collector.stock.supply.InvestorTrendCollectionService;
import com.aaa.collector.stock.supply.InvestorTrendFetch;
import com.aaa.collector.stock.supply.ShortSaleCollectionService;
import com.aaa.collector.stock.supply.ShortSaleFetch;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link BackfillWindowExecutor} corporate_events 시장별 소스 분기 단위 테스트
 * (SPEC-COLLECTOR-OVERSEAS-SPLIT-001 REQ-OSPLIT-063, AC-13).
 *
 * <p>미국 종목은 {@link OverseasSplitCollectionService}(CTRGT011R), 국내 종목은 {@link
 * RevSplitCollectionService} (HHKDB669105C0)로 각각 라우팅되고 서로 침범하지 않음을 검증한다(fetch·persist 양쪽).
 */
@SuppressWarnings("PMD.TooManyFields") // 테스트 클래스 — 다수 의존성 검증을 위한 mock 필드 불가피
@ExtendWith(MockitoExtension.class)
@DisplayName("BackfillWindowExecutor corporate_events 시장별 소스 분기 단위 테스트")
class BackfillWindowExecutorTest {

    /** 초기 anchor로 쓰일 C(t) — 실제 어제(KST)와 겹치지 않는 고정값(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007). */
    private static final LocalDate CONFIRMED = LocalDate.of(2026, 11, 27);

    @Mock private BackfillStatusRepository backfillStatusRepository;
    @Mock private DomesticDailyOhlcvCollectionService domesticOhlcvService;
    @Mock private OverseasDailyOhlcvCollectionService overseasOhlcvService;
    @Mock private ShortSaleCollectionService shortSaleService;
    @Mock private InvestorTrendCollectionService investorTrendService;
    @Mock private CreditBalanceCollectionService creditBalanceService;
    @Mock private RevSplitCollectionService revSplitService;
    @Mock private DividendScheduleCollectionService dividendService;
    @Mock private OverseasSplitCollectionService overseasSplitService;
    @Mock private OverseasDividendBackfillService overseasDividendBackfillService;
    @Mock private BackfillTerminationPolicy terminationPolicy;
    @Mock private BackfillWindowAdvancer windowAdvancer;
    @Mock private BackfillMetrics backfillMetrics;
    @Mock private TransactionTemplate transactionTemplate;
    @Mock private LeaseSession session;

    private BackfillWindowExecutor executor;

    private final LocalDate floor = LocalDate.of(1950, 1, 1);

    @BeforeEach
    void setUp() {
        // SPEC-COLLECTOR-BACKFILL-ROUTER-001 M5: 생성자가 List<BackfillRouteHandler>를 받도록 변경됐다.
        // 실제 핸들러 구현체를 서비스 mock으로 직접 생성해 주입해, 검증 대상(서비스 mock)과 인자 검증 로직을
        // 리팩토링 전후로 동일하게 유지한다(REQ-ROUTER-021/-022 — 핸들러 본체는 기존 switch case 그대로).
        List<BackfillRouteHandler> handlers =
                List.of(
                        new DailyOhlcvRouteHandler(
                                domesticOhlcvService,
                                overseasOhlcvService,
                                windowAdvancer,
                                ConfirmedWriteGuardFixtures.of(
                                        new FixedConfirmedTradeDateGate(CONFIRMED),
                                        ConfirmedWriteGuardFixtures.DEFAULT_NOW)),
                        new ShortSaleDomesticRouteHandler(
                                shortSaleService,
                                ConfirmedWriteGuardFixtures.of(
                                        new FixedConfirmedTradeDateGate(CONFIRMED),
                                        ConfirmedWriteGuardFixtures.DEFAULT_NOW)),
                        new InvestorTrendRouteHandler(
                                investorTrendService,
                                ConfirmedWriteGuardFixtures.of(
                                        new FixedConfirmedTradeDateGate(CONFIRMED),
                                        ConfirmedWriteGuardFixtures.DEFAULT_NOW)),
                        new CreditBalanceRouteHandler(creditBalanceService),
                        new CorporateEventsRouteHandler(
                                revSplitService, overseasSplitService, windowAdvancer),
                        new CorporateEventsDividendRouteHandler(dividendService, windowAdvancer),
                        new CorporateEventsDividendOverseasRouteHandler(
                                overseasDividendBackfillService, windowAdvancer));
        executor =
                new BackfillWindowExecutor(
                        backfillStatusRepository,
                        domesticOhlcvService,
                        overseasOhlcvService,
                        terminationPolicy,
                        windowAdvancer,
                        backfillMetrics,
                        transactionTemplate,
                        new BackfillProperties(),
                        handlers);
    }

    private Stock stock(String symbol, Market market) {
        return Stock.builder()
                .symbol(symbol)
                .nameKo(symbol)
                .market(market)
                .assetType(AssetType.STOCK)
                .active(true)
                .build();
    }

    private BackfillStatus corporateEventsStatus(String symbol) {
        return BackfillStatus.builder()
                .targetType("STOCK")
                .targetCode(symbol)
                .dataTable("corporate_events")
                .status(BackfillStatusType.PENDING)
                .build();
    }

    @Nested
    @DisplayName("fetchWindow — 시장별 소스 분기 (AC-13)")
    class FetchDispatch {

        @Test
        @DisplayName("미국 종목 → OverseasSplitCollectionService(CTRGT011R), RevSplit 미호출")
        void usStock_routesToOverseasSplit() throws InterruptedException {
            when(windowAdvancer.groupAFromDate()).thenReturn(floor);
            Stock aapl = stock("AAPL", Market.NASDAQ);
            when(overseasSplitService.fetchWindowForBackfill(
                            eq(aapl), eq(session), eq(floor), any()))
                    .thenReturn(new OverseasSplitBackfillFetch(List.of(), null, 0));

            executor.fetchWindow(corporateEventsStatus("AAPL"), aapl, session);

            verify(overseasSplitService)
                    .fetchWindowForBackfill(eq(aapl), eq(session), eq(floor), any());
            verify(revSplitService, never()).fetchWindowForBackfill(any(), any(), any(), any());
        }

        @Test
        @DisplayName("국내 종목 → RevSplitCollectionService(HHKDB669105C0), OverseasSplit 미호출 (비회귀)")
        void domesticStock_routesToRevSplit() throws InterruptedException {
            when(windowAdvancer.groupAFromDate()).thenReturn(floor);
            Stock samsung = stock("005930", Market.KOSPI);
            when(revSplitService.fetchWindowForBackfill(eq(samsung), eq(session), eq(floor), any()))
                    .thenReturn(new RevSplitBackfillFetch(List.of(), null, 0));

            executor.fetchWindow(corporateEventsStatus("005930"), samsung, session);

            verify(revSplitService)
                    .fetchWindowForBackfill(eq(samsung), eq(session), eq(floor), any());
            verify(overseasSplitService, never())
                    .fetchWindowForBackfill(any(), any(), any(), any());
        }
    }

    @Nested
    @DisplayName(
            "fetchWindow — 배당 T_DT=anchor (SPEC-COLLECTOR-BACKFILL-GROUPC-001 REQ-GC-011, AC-5)")
    class DividendAnchorFetch {

        private BackfillStatus dividendStatus(String symbol, LocalDate lastCollectedDate) {
            return BackfillStatus.builder()
                    .targetType("STOCK")
                    .targetCode(symbol)
                    .dataTable("corporate_events_dividend")
                    .status(BackfillStatusType.IN_PROGRESS)
                    .lastCollectedDate(lastCollectedDate)
                    .build();
        }

        @Test
        @DisplayName("AC-5: T_DT=anchor(윈도우 진행점)로 조회 — today 고정 아님")
        void dividendFetch_usesAnchorAsUpperBound() throws InterruptedException {
            when(windowAdvancer.groupAFromDate()).thenReturn(floor);
            LocalDate anchor = LocalDate.of(2025, 1, 1);
            when(windowAdvancer.nextAnchor(any())).thenReturn(anchor);
            Stock samsung = stock("005930", Market.KOSPI);
            when(dividendService.fetchWindowForBackfill(
                            eq(samsung), eq(session), eq(floor), eq(anchor)))
                    .thenReturn(new DividendBackfillFetch(List.of(), null, 0));

            executor.fetchWindow(
                    dividendStatus("005930", LocalDate.of(2025, 3, 1)), samsung, session);

            verify(dividendService)
                    .fetchWindowForBackfill(eq(samsung), eq(session), eq(floor), eq(anchor));
        }
    }

    @Nested
    @DisplayName(
            "fetchWindow — corporate_events_dividend_overseas 배선 (SPEC-COLLECTOR-OVERSEAS-DIVIDEND-WINDOW-001"
                    + " REQ-ODW-080, AC-ODW-013)")
    class OverseasDividendBackfillDispatch {

        private BackfillStatus overseasDividendStatus(String symbol) {
            return BackfillStatus.builder()
                    .targetType("STOCK")
                    .targetCode(symbol)
                    .dataTable("corporate_events_dividend_overseas")
                    .status(BackfillStatusType.PENDING)
                    .build();
        }

        @Test
        @DisplayName(
                "AC-ODW-013: corporate_events_dividend_overseas → OverseasDividendBackfillService"
                        + ".fetchWindowForBackfill(floor, today)")
        void overseasDividendFetch_routesToNewService() throws InterruptedException {
            when(windowAdvancer.groupAFromDate()).thenReturn(floor);
            Stock aapl = stock("AAPL", Market.NASDAQ);
            when(overseasDividendBackfillService.fetchWindowForBackfill(
                            eq(aapl), eq(session), eq(floor), any()))
                    .thenReturn(new OverseasDividendBackfillFetch(List.of(), null, 0));

            executor.fetchWindow(overseasDividendStatus("AAPL"), aapl, session);

            verify(overseasDividendBackfillService)
                    .fetchWindowForBackfill(eq(aapl), eq(session), eq(floor), any());
        }

        @Test
        @DisplayName("코드리뷰 W-2a: listedDate가 anchor(고정 플로어)보다 최근이면 listedDate를 floor로 사용")
        void overseasDividendFetch_clampsFloorToListedDateWhenLater() throws InterruptedException {
            when(windowAdvancer.groupAFromDate()).thenReturn(floor);
            LocalDate listedDate = LocalDate.of(1980, 3, 17); // anchor(1950-01-01)보다 최근
            Stock aapl =
                    Stock.builder()
                            .symbol("AAPL")
                            .nameKo("AAPL")
                            .market(Market.NASDAQ)
                            .assetType(AssetType.STOCK)
                            .active(true)
                            .listedDate(listedDate)
                            .build();
            when(overseasDividendBackfillService.fetchWindowForBackfill(
                            eq(aapl), eq(session), eq(listedDate), any()))
                    .thenReturn(new OverseasDividendBackfillFetch(List.of(), null, 0));

            executor.fetchWindow(overseasDividendStatus("AAPL"), aapl, session);

            verify(overseasDividendBackfillService)
                    .fetchWindowForBackfill(eq(aapl), eq(session), eq(listedDate), any());
        }

        @Test
        @DisplayName("코드리뷰 W-2a: listedDate가 null이면 anchor(고정 플로어)를 그대로 사용")
        void overseasDividendFetch_fallsBackToAnchorWhenListedDateNull()
                throws InterruptedException {
            when(windowAdvancer.groupAFromDate()).thenReturn(floor);
            Stock aapl = stock("AAPL", Market.NASDAQ); // listedDate 미설정(null)
            when(overseasDividendBackfillService.fetchWindowForBackfill(
                            eq(aapl), eq(session), eq(floor), any()))
                    .thenReturn(new OverseasDividendBackfillFetch(List.of(), null, 0));

            executor.fetchWindow(overseasDividendStatus("AAPL"), aapl, session);

            verify(overseasDividendBackfillService)
                    .fetchWindowForBackfill(eq(aapl), eq(session), eq(floor), any());
        }
    }

    @Nested
    @DisplayName("persistWindow — fetchDto 타입별 소스 분기 (AC-13)")
    class PersistDispatch {

        private BackfillStatus mockedStatus(String symbol) {
            BackfillStatus status = mock(BackfillStatus.class);
            when(status.getId()).thenReturn(1L);
            when(status.getDataTable()).thenReturn("corporate_events");
            Mockito.lenient().when(status.getTargetCode()).thenReturn(symbol);
            Mockito.lenient().when(status.getLastCollectedDate()).thenReturn(null);
            Mockito.lenient().when(status.getLastRowCount()).thenReturn(null);
            when(backfillStatusRepository.findById(1L)).thenReturn(Optional.of(status));
            return status;
        }

        @Test
        @DisplayName("OverseasSplitBackfillFetch → overseasSplitService.persistWindowForBackfill")
        void overseasFetchDto_routesToOverseasPersist() {
            Stock aapl = stock("AAPL", Market.NASDAQ);
            BackfillStatus status = mockedStatus("AAPL");
            LocalDate oldest = LocalDate.of(2020, 8, 31);
            OverseasSplitBackfillFetch fetch = new OverseasSplitBackfillFetch(List.of(), oldest, 1);
            when(overseasSplitService.persistWindowForBackfill(fetch))
                    .thenReturn(new BackfillWindowResult(oldest, 1, 1));
            when(terminationPolicy.decide(any()))
                    .thenReturn(TerminationDecision.completed(0, false));

            executor.persistWindow(status, aapl, FetchEnvelope.notApplicable(fetch));

            verify(overseasSplitService).persistWindowForBackfill(fetch);
            verify(revSplitService, never()).persistWindowForBackfill(any());
        }

        @Test
        @DisplayName("RevSplitBackfillFetch → revSplitService.persistWindowForBackfill (비회귀)")
        void domesticFetchDto_routesToRevSplitPersist() {
            Stock samsung = stock("005930", Market.KOSPI);
            BackfillStatus status = mockedStatus("005930");
            LocalDate oldest = LocalDate.of(2018, 5, 2);
            RevSplitBackfillFetch fetch = new RevSplitBackfillFetch(List.of(), oldest, 1);
            when(revSplitService.persistWindowForBackfill(fetch))
                    .thenReturn(new BackfillWindowResult(oldest, 1, 1));
            when(terminationPolicy.decide(any()))
                    .thenReturn(TerminationDecision.completed(0, false));

            executor.persistWindow(status, samsung, FetchEnvelope.notApplicable(fetch));

            verify(revSplitService).persistWindowForBackfill(fetch);
            verify(overseasSplitService, never()).persistWindowForBackfill(any());
        }

        @Test
        @DisplayName(
                "AC-ODW-013: OverseasDividendBackfillFetch →"
                        + " overseasDividendBackfillService.persistWindowForBackfill")
        void overseasDividendFetchDto_routesToNewPersist() {
            Stock aapl = stock("AAPL", Market.NASDAQ);
            BackfillStatus status = mockedStatus("AAPL");
            // SPEC-COLLECTOR-BACKFILL-ROUTER-001 M5: routePersist가 이제 dataTable 키로 핸들러를 조회한다
            // (REQ-ROUTER-003) — mockedStatus(symbol)의 기본 dataTable="corporate_events"는 이 fetchDto
            // 타입(OverseasDividendBackfillFetch)의 실제 논리 키가 아니므로 명시적으로 재정의한다. fetchDto
            // 인스턴스 타입만으로 분기하던 구 switch 시절에는 무관했던 값이 이제는 라우팅 키로 쓰인다.
            when(status.getDataTable()).thenReturn("corporate_events_dividend_overseas");
            LocalDate oldest = LocalDate.of(2020, 8, 31);
            OverseasDividendBackfillFetch fetch =
                    new OverseasDividendBackfillFetch(List.of(), oldest, 1);
            when(overseasDividendBackfillService.persistWindowForBackfill(fetch))
                    .thenReturn(new BackfillWindowResult(oldest, 1, 1));
            when(terminationPolicy.decide(any()))
                    .thenReturn(TerminationDecision.completed(0, false));

            executor.persistWindow(status, aapl, FetchEnvelope.notApplicable(fetch));

            verify(overseasDividendBackfillService).persistWindowForBackfill(fetch);
        }
    }

    @Nested
    @DisplayName("isRetryable — 캡 포화 예외 비재시도 분류 (REQ-GC-014, AC-7)")
    class IsRetryableCapSaturated {

        @Test
        @DisplayName("REQ-GC-014: RevSplitBackfillCapSaturatedException → 비재시도(false)")
        void capSaturatedException_notRetryable() {
            boolean retryable =
                    executor.isRetryable(
                            new RevSplitBackfillCapSaturatedException("cap saturated"));

            assertThat(retryable).isFalse();
        }

        @Test
        @DisplayName("회귀: 일반 RuntimeException은 여전히 재시도 가능(true)")
        void otherRuntimeException_stillRetryable() {
            boolean retryable = executor.isRetryable(new RuntimeException("transient"));

            assertThat(retryable).isTrue();
        }

        @Test
        @DisplayName(
                "코드리뷰 W-2b: OverseasDividendBackfillPrefetchFailedException도 이 메서드 단독으로는 재시도 가능(true) —"
                        + " attemptCount 상한 판정은 BackfillOrchestrator가 별도로 수행한다")
        void overseasDividendPrefetchFailedException_stillRetryableByTypeAlone() {
            boolean retryable =
                    executor.isRetryable(
                            new OverseasDividendBackfillPrefetchFailedException("transient"));

            assertThat(retryable).isTrue();
        }
    }

    @Nested
    @DisplayName(
            "persistLegacy markVerified 게이트 (SPEC-COLLECTOR-BACKFILL-GROUPC-001 REQ-GC-007/010/021,"
                    + " AC-4/AC-8)")
    class MarkVerifiedGate {

        private BackfillStatus mockedStatus(String symbol, String dataTable) {
            BackfillStatus status = mock(BackfillStatus.class);
            when(status.getId()).thenReturn(1L);
            when(status.getDataTable()).thenReturn(dataTable);
            Mockito.lenient().when(status.getTargetCode()).thenReturn(symbol);
            Mockito.lenient().when(status.getLastCollectedDate()).thenReturn(null);
            Mockito.lenient().when(status.getLastRowCount()).thenReturn(null);
            when(backfillStatusRepository.findById(1L)).thenReturn(Optional.of(status));
            return status;
        }

        @Test
        @DisplayName("AC-4: GROUP_C(corporate_events) 완료 시 markVerified 호출")
        void groupC_completed_marksVerified() {
            Stock samsung = stock("005930", Market.KOSPI);
            BackfillStatus status = mockedStatus("005930", "corporate_events");
            LocalDate oldest = LocalDate.of(2018, 5, 2);
            RevSplitBackfillFetch fetch = new RevSplitBackfillFetch(List.of(), oldest, 1);
            when(revSplitService.persistWindowForBackfill(fetch))
                    .thenReturn(new BackfillWindowResult(oldest, 1, 1));
            when(terminationPolicy.decide(any()))
                    .thenReturn(TerminationDecision.completed(0, false));

            executor.persistWindow(status, samsung, FetchEnvelope.notApplicable(fetch));

            verify(status).markVerified(any());
        }

        @Test
        @DisplayName(
                "AC-ODW-013: GROUP_C(corporate_events_dividend_overseas) 완료 시 markVerified 호출"
                        + " (REQ-ODW-080)")
        void overseasDividendGroupC_completed_marksVerified() {
            Stock aapl = stock("AAPL", Market.NASDAQ);
            BackfillStatus status = mockedStatus("AAPL", "corporate_events_dividend_overseas");
            LocalDate oldest = LocalDate.of(2020, 8, 31);
            OverseasDividendBackfillFetch fetch =
                    new OverseasDividendBackfillFetch(List.of(), oldest, 1);
            when(overseasDividendBackfillService.persistWindowForBackfill(fetch))
                    .thenReturn(new BackfillWindowResult(oldest, 1, 1));
            when(terminationPolicy.decide(any()))
                    .thenReturn(TerminationDecision.completed(0, false));

            executor.persistWindow(status, aapl, FetchEnvelope.notApplicable(fetch));

            verify(status).markVerified(any());
        }

        @Test
        @DisplayName("AC-8: GROUP_A corporate_events_dividend 절대 플로어 완료 시 markVerified 호출")
        void dividendGroupA_completed_marksVerified() {
            Stock samsung = stock("005930", Market.KOSPI);
            BackfillStatus status = mockedStatus("005930", "corporate_events_dividend");
            LocalDate oldest = LocalDate.of(2015, 3, 31);
            DividendBackfillFetch fetch = new DividendBackfillFetch(List.of(), oldest, 1);
            when(dividendService.persistWindowForBackfill(fetch))
                    .thenReturn(new BackfillWindowResult(oldest, 1, 1));
            when(terminationPolicy.decide(any()))
                    .thenReturn(TerminationDecision.completed(0, false));

            executor.persistWindow(status, samsung, FetchEnvelope.notApplicable(fetch));

            verify(status).markVerified(any());
        }

        @Test
        @DisplayName(
                "AC-8 음성: GROUP_A corporate_events_dividend IN_PROGRESS(100행 캡)면 markVerified 미호출")
        void dividendGroupA_inProgress_doesNotMarkVerified() {
            Stock samsung = stock("005930", Market.KOSPI);
            BackfillStatus status = mockedStatus("005930", "corporate_events_dividend");
            LocalDate oldest = LocalDate.of(2015, 3, 31);
            DividendBackfillFetch fetch = new DividendBackfillFetch(List.of(), oldest, 100);
            when(dividendService.persistWindowForBackfill(fetch))
                    .thenReturn(new BackfillWindowResult(oldest, 100, 100));
            when(terminationPolicy.decide(any())).thenReturn(TerminationDecision.inProgress(0));

            executor.persistWindow(status, samsung, FetchEnvelope.notApplicable(fetch));

            verify(status, never()).markVerified(any());
        }

        @Test
        @DisplayName("회귀: GROUP_B(short_sale_domestic) 완료여도 markVerified 미호출(대상 아님)")
        void groupB_completed_doesNotMarkVerified() {
            Stock samsung = stock("005930", Market.KOSPI);
            BackfillStatus status = mockedStatus("005930", "short_sale_domestic");
            Mockito.lenient().when(status.getStaleCount()).thenReturn(0);
            ShortSaleFetch fetch = mock(ShortSaleFetch.class);
            when(shortSaleService.persistWindow(eq(status), eq(samsung), eq(fetch)))
                    .thenReturn(BackfillWindowResult.EMPTY);
            when(terminationPolicy.decide(any()))
                    .thenReturn(TerminationDecision.completed(0, false));

            executor.persistWindow(status, samsung, FetchEnvelope.notApplicable(fetch));

            verify(status, never()).markVerified(any());
        }
    }

    @Nested
    @DisplayName(
            "resolveAnchor — GROUP_B 초기 anchor delisted_at floor (SPEC-COLLECTOR-BACKFILL-013"
                    + " AC-1/AC-2/AC-3)")
    class GroupBInitialAnchor {

        private static final ZoneId KST = ZoneId.of("Asia/Seoul");

        private BackfillStatus groupBStatus(String symbol, String dataTable) {
            return BackfillStatus.builder()
                    .targetType("STOCK")
                    .targetCode(symbol)
                    .dataTable(dataTable)
                    .status(BackfillStatusType.PENDING)
                    .build();
        }

        @Test
        @DisplayName("AC-1: 상폐 확정 종목(delistedAt!=null) → anchor=delistedAt")
        void delistedStock_anchorIsDelistedAt() throws InterruptedException {
            LocalDate delistedAt = LocalDate.of(2025, 12, 1);
            Stock delisted =
                    Stock.builder()
                            .symbol("010620")
                            .nameKo("HD현대미포")
                            .market(Market.KOSPI)
                            .assetType(AssetType.STOCK)
                            .active(false)
                            .delistedAt(delistedAt)
                            .build();
            ArgumentCaptor<LocalDate> anchorCaptor = ArgumentCaptor.forClass(LocalDate.class);
            when(investorTrendService.fetchWindow(
                            anchorCaptor.capture(), eq(delisted), eq(session)))
                    .thenReturn(new InvestorTrendFetch(List.of(), null, 0));

            executor.fetchWindow(groupBStatus("010620", "investor_trend"), delisted, session);

            assertThat(anchorCaptor.getValue()).isEqualTo(delistedAt);
        }

        @Test
        @DisplayName(
                "AC-2: 활성 종목(delistedAt==null) investor_trend → anchor = 확정 거래일 상한 C(t)"
                        + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007)")
        void activeStock_anchorIsConfirmedTradeDate() throws InterruptedException {
            Stock active = stock("005930", Market.KOSPI);
            ArgumentCaptor<LocalDate> anchorCaptor = ArgumentCaptor.forClass(LocalDate.class);
            when(investorTrendService.fetchWindow(anchorCaptor.capture(), eq(active), eq(session)))
                    .thenReturn(new InvestorTrendFetch(List.of(), null, 0));

            executor.fetchWindow(groupBStatus("005930", "investor_trend"), active, session);

            assertThat(anchorCaptor.getValue()).isEqualTo(CONFIRMED);
        }

        @Test
        @DisplayName("short_sale_domestic 활성 종목 → anchor = C(t) (REQ-AM2-007)")
        void shortSaleActiveStock_anchorIsConfirmedTradeDate() throws InterruptedException {
            Stock active = stock("005930", Market.KOSPI);
            ArgumentCaptor<BackfillStatus> statusCaptor =
                    ArgumentCaptor.forClass(BackfillStatus.class);
            when(shortSaleService.fetchWindow(statusCaptor.capture(), eq(active), eq(session)))
                    .thenReturn(new ShortSaleFetch(List.of(), null, 0));

            executor.fetchWindow(groupBStatus("005930", "short_sale_domestic"), active, session);

            assertThat(statusCaptor.getValue().getLastCollectedDate()).isEqualTo(CONFIRMED);
        }

        @Test
        @DisplayName("credit_balance 활성 종목 → anchor = 어제(KST) — 변경 없음(REQ-AM2-007)")
        void creditBalanceActiveStock_anchorUnchanged() throws InterruptedException {
            Stock active = stock("005930", Market.KOSPI);
            ArgumentCaptor<BackfillStatus> statusCaptor =
                    ArgumentCaptor.forClass(BackfillStatus.class);
            when(creditBalanceService.fetchWindow(statusCaptor.capture(), eq(active), eq(session)))
                    .thenReturn(new CreditBalanceFetch(List.of(), null, 0));

            executor.fetchWindow(groupBStatus("005930", "credit_balance"), active, session);

            assertThat(statusCaptor.getValue().getLastCollectedDate())
                    .isEqualTo(LocalDate.now(KST).minusDays(1));
        }

        @Test
        @DisplayName("short_sale_domestic 상폐 종목 → anchor = delistedAt 유지(REQ-AM2-007)")
        void shortSaleDelistedStock_anchorIsDelistedAt() throws InterruptedException {
            LocalDate delistedAt = LocalDate.of(2025, 12, 1);
            Stock delisted =
                    Stock.builder()
                            .symbol("010620")
                            .nameKo("HD현대미포")
                            .market(Market.KOSPI)
                            .assetType(AssetType.STOCK)
                            .active(false)
                            .delistedAt(delistedAt)
                            .build();
            ArgumentCaptor<BackfillStatus> statusCaptor =
                    ArgumentCaptor.forClass(BackfillStatus.class);
            when(shortSaleService.fetchWindow(statusCaptor.capture(), eq(delisted), eq(session)))
                    .thenReturn(new ShortSaleFetch(List.of(), null, 0));

            executor.fetchWindow(groupBStatus("010620", "short_sale_domestic"), delisted, session);

            assertThat(statusCaptor.getValue().getLastCollectedDate()).isEqualTo(delistedAt);
        }

        @Test
        @DisplayName(
                "AC-3: GROUP_A(daily_ohlcv)는 delistedAt 분기 미적용 — 국내는 C(t)"
                        + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007)")
        void groupA_delistedAt_notApplied() throws InterruptedException {
            LocalDate delistedAt = LocalDate.of(2025, 12, 1);
            Stock delisted =
                    Stock.builder()
                            .symbol("010620")
                            .nameKo("HD현대미포")
                            .market(Market.KOSPI)
                            .assetType(AssetType.STOCK)
                            .active(false)
                            .delistedAt(delistedAt)
                            .build();
            when(windowAdvancer.groupAFromDate()).thenReturn(floor);
            ArgumentCaptor<LocalDate> anchorCaptor = ArgumentCaptor.forClass(LocalDate.class);
            when(domesticOhlcvService.fetchWindow(
                            eq(floor), anchorCaptor.capture(), eq(delisted), eq(session)))
                    .thenReturn(new DomesticDailyOhlcvFetch(List.of(), null, 0, 0));

            executor.fetchWindow(groupBStatus("010620", "daily_ohlcv"), delisted, session);

            // GROUP_A 분기는 delistedAt을 반영하지 않는다(REQ-BACKFILL-173). 국내 daily_ohlcv 초기 anchor는 C(t)다.
            assertThat(anchorCaptor.getValue()).isEqualTo(CONFIRMED);
        }
    }

    @Nested
    @DisplayName(
            "resolveAnchor — GROUP_B probe 재개 (SPEC-COLLECTOR-BACKFILL-013 REQ-BACKFILL-164, v0.4.0"
                    + " 정정)")
    class GroupBProbeResumeAnchor {

        @Test
        @DisplayName(
                "last_collected_date!=null && last_row_count==null → probe 커서 그대로 재개(nextAnchor 재적용"
                        + " 안 함)")
        void probeCursorResumed_withoutReapplyingNextAnchor() throws InterruptedException {
            LocalDate probeCursor = LocalDate.of(1995, 6, 1);
            BackfillStatus status =
                    BackfillStatus.builder()
                            .targetType("STOCK")
                            .targetCode("010620")
                            .dataTable("investor_trend")
                            .status(BackfillStatusType.IN_PROGRESS)
                            .lastCollectedDate(probeCursor)
                            .lastRowCount(null)
                            .build();
            Stock stock = stock("010620", Market.KOSPI);
            ArgumentCaptor<LocalDate> anchorCaptor = ArgumentCaptor.forClass(LocalDate.class);
            when(investorTrendService.fetchWindow(anchorCaptor.capture(), eq(stock), eq(session)))
                    .thenReturn(new InvestorTrendFetch(List.of(), null, 0));

            executor.fetchWindow(status, stock, session);

            assertThat(anchorCaptor.getValue()).isEqualTo(probeCursor);
            verify(windowAdvancer, never()).nextAnchor(any());
        }

        @Test
        @DisplayName("last_row_count!=null(실데이터 확보) → 기존 nextAnchor(oldest−1일) walk-back으로 분기(무회귀)")
        void realDataFound_usesExistingNextAnchor() throws InterruptedException {
            LocalDate oldest = LocalDate.of(2020, 3, 1);
            LocalDate nextAnchor = LocalDate.of(2020, 2, 29);
            BackfillStatus status =
                    BackfillStatus.builder()
                            .targetType("STOCK")
                            .targetCode("010620")
                            .dataTable("investor_trend")
                            .status(BackfillStatusType.IN_PROGRESS)
                            .lastCollectedDate(oldest)
                            .lastRowCount(30)
                            .build();
            Stock stock = stock("010620", Market.KOSPI);
            when(windowAdvancer.nextAnchor(oldest)).thenReturn(nextAnchor);
            ArgumentCaptor<LocalDate> anchorCaptor = ArgumentCaptor.forClass(LocalDate.class);
            when(investorTrendService.fetchWindow(anchorCaptor.capture(), eq(stock), eq(session)))
                    .thenReturn(new InvestorTrendFetch(List.of(), null, 0));

            executor.fetchWindow(status, stock, session);

            assertThat(anchorCaptor.getValue()).isEqualTo(nextAnchor);
        }
    }

    @Nested
    @DisplayName(
            "persistLegacy — GROUP_B probe-continue anchor 전진 (SPEC-COLLECTOR-BACKFILL-013 REQ-BACKFILL-164)")
    class GroupBProbeContinuePersist {

        private BackfillStatus mockedGroupBStatus(
                String symbol, String dataTable, LocalDate lastCollectedDate) {
            BackfillStatus status = mock(BackfillStatus.class);
            when(status.getId()).thenReturn(1L);
            when(status.getDataTable()).thenReturn(dataTable);
            Mockito.lenient().when(status.getTargetCode()).thenReturn(symbol);
            Mockito.lenient().when(status.getLastCollectedDate()).thenReturn(lastCollectedDate);
            Mockito.lenient().when(status.getLastRowCount()).thenReturn(null);
            Mockito.lenient().when(status.getStaleCount()).thenReturn(0);
            when(backfillStatusRepository.findById(1L)).thenReturn(Optional.of(status));
            return status;
        }

        @Test
        @DisplayName(
                "AC-4: probe-continue 결정 시 anchor를 stride 전진하고 last_collected_date에 겸용 persist,"
                        + " IN_PROGRESS 유지")
        void probeContinue_advancesAnchorAndPersistsToLastCollectedDate() {
            Stock stock = stock("010620", Market.KOSPI);
            LocalDate probedAnchor = LocalDate.of(2020, 1, 1);
            BackfillStatus status =
                    mockedGroupBStatus("010620", "short_sale_domestic", probedAnchor);
            ShortSaleFetch fetch = mock(ShortSaleFetch.class);
            when(shortSaleService.persistWindow(eq(status), eq(stock), eq(fetch)))
                    .thenReturn(BackfillWindowResult.EMPTY);
            when(terminationPolicy.decide(any())).thenReturn(TerminationDecision.continueProbing());
            LocalDate advanced = LocalDate.of(2019, 10, 3);
            when(windowAdvancer.nextGroupBProbeAnchor(
                            eq("short_sale_domestic"), eq(probedAnchor), any()))
                    .thenReturn(advanced);

            executor.persistWindow(status, stock, FetchEnvelope.notApplicable(fetch, probedAnchor));

            verify(status).advance(BackfillStatusType.IN_PROGRESS, advanced, 0, null);
        }

        @Test
        @DisplayName("음성: floor 도달로 COMPLETED 결정이면 probe 전진 로직 미호출(무한 걸음 방지)")
        void floorReached_completed_doesNotAdvanceProbeAnchor() {
            Stock stock = stock("010620", Market.KOSPI);
            LocalDate probedAnchor = LocalDate.of(1985, 1, 4);
            BackfillStatus status =
                    mockedGroupBStatus("010620", "short_sale_domestic", probedAnchor);
            ShortSaleFetch fetch = mock(ShortSaleFetch.class);
            when(shortSaleService.persistWindow(eq(status), eq(stock), eq(fetch)))
                    .thenReturn(BackfillWindowResult.EMPTY);
            when(terminationPolicy.decide(any()))
                    .thenReturn(TerminationDecision.completed(0, false));

            executor.persistWindow(status, stock, FetchEnvelope.notApplicable(fetch, probedAnchor));

            verify(windowAdvancer, never()).nextGroupBProbeAnchor(any(), any(), any());
            verify(status).advance(eq(BackfillStatusType.COMPLETED), any(), eq(0), any());
        }
    }

    @Nested
    @DisplayName(
            "resolveAnchor — 국내 세 테이블 초기 anchor = C(t) (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007, AC-AM2-007)")
    class ConfirmedTradeDateAnchor {

        private static final ZoneId KST = ZoneId.of("Asia/Seoul");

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

        /** 실제 {@link MarketSessionGate}로 C(t)를 계산하는 실행기. {@code calendar}가 null이면 캘린더 미로드. */
        private BackfillWindowExecutor executorAt(
                String kstDateTime, Map<LocalDate, Boolean> calendar) {
            Clock clock =
                    Clock.fixed(LocalDateTime.parse(kstDateTime).atZone(KST).toInstant(), KST);
            MarketSessionGate gate =
                    new MarketSessionGate(
                            new SimpleMeterRegistry(),
                            new KisMarketSchedule(clock),
                            clock,
                            mock(MarketCalendarRepository.class));
            if (calendar != null) {
                gate.updateCalendar(calendar);
            }
            DomesticConfirmedWriteGuard guard =
                    new DomesticConfirmedWriteGuard(gate, clock, new SimpleMeterRegistry());
            return new BackfillWindowExecutor(
                    backfillStatusRepository,
                    domesticOhlcvService,
                    overseasOhlcvService,
                    terminationPolicy,
                    windowAdvancer,
                    backfillMetrics,
                    transactionTemplate,
                    new BackfillProperties(),
                    List.of(
                            new DailyOhlcvRouteHandler(
                                    domesticOhlcvService,
                                    overseasOhlcvService,
                                    windowAdvancer,
                                    guard),
                            new ShortSaleDomesticRouteHandler(shortSaleService, guard),
                            new InvestorTrendRouteHandler(investorTrendService, guard),
                            new CreditBalanceRouteHandler(creditBalanceService)));
        }

        private BackfillStatus pending(String dataTable) {
            return BackfillStatus.builder()
                    .targetType("STOCK")
                    .targetCode("005930")
                    .dataTable(dataTable)
                    .status(BackfillStatusType.PENDING)
                    .build();
        }

        /** 세 테이블 각각의 초기 anchor를 캡처해 돌려준다. */
        private List<LocalDate> anchorsAt(String kstDateTime) throws InterruptedException {
            BackfillWindowExecutor at = executorAt(kstDateTime, decemberWeekdays());
            Stock active = stock("005930", Market.KOSPI);
            when(windowAdvancer.groupAFromDate()).thenReturn(floor);
            ArgumentCaptor<LocalDate> dailyAnchor = ArgumentCaptor.forClass(LocalDate.class);
            when(domesticOhlcvService.fetchWindow(
                            eq(floor), dailyAnchor.capture(), eq(active), eq(session)))
                    .thenReturn(new DomesticDailyOhlcvFetch(List.of(), null, 0, 100));
            ArgumentCaptor<LocalDate> investorAnchor = ArgumentCaptor.forClass(LocalDate.class);
            when(investorTrendService.fetchWindow(
                            investorAnchor.capture(), eq(active), eq(session)))
                    .thenReturn(new InvestorTrendFetch(List.of(), null, 0));
            ArgumentCaptor<BackfillStatus> shortStatus =
                    ArgumentCaptor.forClass(BackfillStatus.class);
            when(shortSaleService.fetchWindow(shortStatus.capture(), eq(active), eq(session)))
                    .thenReturn(new ShortSaleFetch(List.of(), null, 0));

            at.fetchWindow(pending("daily_ohlcv"), active, session);
            at.fetchWindow(pending("investor_trend"), active, session);
            at.fetchWindow(pending("short_sale_domestic"), active, session);

            return List.of(
                    dailyAnchor.getValue(),
                    investorAnchor.getValue(),
                    shortStatus.getValue().getLastCollectedDate());
        }

        @Test
        @DisplayName("화 02:00 — 세 테이블 초기 anchor = 금 12-11")
        void tuesday0200_anchorIsFriday() throws InterruptedException {
            assertThat(anchorsAt("2026-12-15T02:00:00")).containsOnly(LocalDate.of(2026, 12, 11));
        }

        @Test
        @DisplayName("토 10:00 — 세 테이블 초기 anchor = 목 12-17")
        void saturday1000_anchorIsThursday() throws InterruptedException {
            assertThat(anchorsAt("2026-12-19T10:00:00")).containsOnly(LocalDate.of(2026, 12, 17));
        }

        @Test
        @DisplayName("토 14:00 — 세 테이블 초기 anchor = 목 12-17")
        void saturday1400_anchorIsThursday() throws InterruptedException {
            assertThat(anchorsAt("2026-12-19T14:00:00")).containsOnly(LocalDate.of(2026, 12, 17));
        }

        @Test
        @DisplayName("C(t) 계산 불가(캘린더 미로드) — 초기 anchor를 정하지 못하고 KIS 조회 없이 예외로 막는다")
        void notComputable_throwsWithoutFetch() {
            BackfillWindowExecutor at = executorAt("2026-12-19T10:00:00", null);
            Stock active = stock("005930", Market.KOSPI);

            assertThatThrownBy(() -> at.fetchWindow(pending("investor_trend"), active, session))
                    .isInstanceOf(ConfirmedTradeDateUnavailableException.class);
            verifyNoInteractions(investorTrendService);
        }

        @Test
        @DisplayName("C(t) 계산 불가여도 credit_balance 초기 anchor는 변경 없이 어제(KST)")
        void notComputable_creditBalanceUnaffected() throws InterruptedException {
            BackfillWindowExecutor at = executorAt("2026-12-19T10:00:00", null);
            Stock active = stock("005930", Market.KOSPI);
            when(creditBalanceService.fetchWindow(any(), eq(active), eq(session)))
                    .thenReturn(new CreditBalanceFetch(List.of(), null, 0));

            at.fetchWindow(pending("credit_balance"), active, session);

            verify(creditBalanceService).fetchWindow(any(), eq(active), eq(session));
        }
    }
}
