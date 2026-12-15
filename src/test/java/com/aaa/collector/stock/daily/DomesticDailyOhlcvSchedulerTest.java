package com.aaa.collector.stock.daily;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.observability.BatchMetrics;
import com.aaa.collector.stock.supply.DomesticSupplyDemandCollectionService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.scheduling.annotation.Scheduled;

@DisplayName("DomesticDailyOhlcvScheduler 단위 테스트")
class DomesticDailyOhlcvSchedulerTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 실행일 R = 2026-12-15(화). */
    private static final LocalDate RUN_DAY = LocalDate.of(2026, 12, 15);

    /** 대상일 C(t) = 직전 개장일 2026-12-14(월). */
    private static final LocalDate TARGET = LocalDate.of(2026, 12, 14);

    private DomesticDailyOhlcvCollectionService collectionService;
    private DailyCompletePublisher publisher;
    private DomesticSupplyDemandCollectionService supplyDemandService;
    private BatchMetrics batchMetrics;
    private MarketOpenGate marketOpenGate;
    private MeterRegistry registry;
    private DomesticDailyOhlcvScheduler scheduler;

    @BeforeEach
    void setUp() {
        collectionService = mock(DomesticDailyOhlcvCollectionService.class);
        publisher = mock(DailyCompletePublisher.class);
        supplyDemandService = mock(DomesticSupplyDemandCollectionService.class);
        batchMetrics = mock(BatchMetrics.class);
        marketOpenGate = mock(MarketOpenGate.class);
        registry = new SimpleMeterRegistry();
        Clock clock =
                Clock.fixed(
                        LocalDateTime.parse("2026-12-15T07:00:00").atZone(KST).toInstant(), KST);
        DomesticConfirmedWriteGuard guard =
                new DomesticConfirmedWriteGuard(marketOpenGate, clock, registry);
        scheduler =
                new DomesticDailyOhlcvScheduler(
                        collectionService,
                        publisher,
                        supplyDemandService,
                        batchMetrics,
                        marketOpenGate,
                        guard);
        // 기본값: 실행일 R은 개장일이고 C(t)를 계산할 수 있다
        when(marketOpenGate.confirmedTradeDate()).thenReturn(Optional.of(TARGET));
        when(marketOpenGate.isOpenDay(RUN_DAY)).thenReturn(true);
    }

    private double chainSkipCount() {
        return registry.get(DomesticConfirmedWriteGuard.SKIP_COUNTER_NAME)
                .tag("path", DomesticConfirmedWriteGuard.PATH_CHAIN)
                .counter()
                .count();
    }

    @Nested
    @DisplayName("cron 어노테이션 검증 (REQ-BATCH-050, REQ-BATCH-051)")
    class ScheduledAnnotation {

        @Test
        @DisplayName(
                "cron='0 0 7 * * MON-FRI', zone='Asia/Seoul'"
                        + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002 — 다음 개장일 07:00)")
        void collectDaily_hasCorrectScheduledAnnotation() throws NoSuchMethodException {
            Method method = DomesticDailyOhlcvScheduler.class.getMethod("collectDaily");
            Scheduled scheduled = method.getAnnotation(Scheduled.class);

            assertThat(scheduled).isNotNull();
            assertThat(scheduled.cron()).isEqualTo("0 0 7 * * MON-FRI");
            assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
        }

        @Test
        @DisplayName("fixedDelay/fixedRate 미사용 — cron만 사용 (REQ-BATCH-051, AC-6 S6-2)")
        void collectDaily_noFixedDelayOrRate() throws NoSuchMethodException {
            Method method = DomesticDailyOhlcvScheduler.class.getMethod("collectDaily");
            Scheduled scheduled = method.getAnnotation(Scheduled.class);

            assertThat(scheduled.fixedDelay()).isEqualTo(-1L);
            assertThat(scheduled.fixedRate()).isEqualTo(-1L);
            assertThat(scheduled.fixedDelayString()).isEmpty();
            assertThat(scheduled.fixedRateString()).isEmpty();
        }
    }

    @Nested
    @DisplayName("대상일 = C(t) (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-003, AC-AM2-003)")
    class TargetTradeDate {

        @Test
        @DisplayName("화 07:00 — 일봉·수급 모두 대상일 C(t)=월 12-14로 호출한다(오늘 12-15 아님)")
        void collectsConfirmedTradeDate() {
            CollectionResult result = new CollectionResult(5, 5, 0);
            when(collectionService.collect(TARGET)).thenReturn(result);

            scheduler.collectDaily();

            verify(collectionService).collect(TARGET);
            verify(supplyDemandService).collectAll(TARGET);
            verify(collectionService, never()).collect(RUN_DAY);
        }
    }

    @Nested
    @DisplayName("휴장일 (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-004, AC-AM2-004)")
    class NonOpenDay {

        @Test
        @DisplayName("평일 휴장일 07:00 — KIS 수집·발행 0회, 체인 2라벨 0-집계 스탬프만 남긴다")
        void holiday_collectsNothingAndStampsZero() {
            when(marketOpenGate.isOpenDay(RUN_DAY)).thenReturn(false);

            scheduler.collectDaily();

            verifyNoInteractions(collectionService, publisher);
            verify(supplyDemandService).recordChainNonOpenDaySkip();
            verify(supplyDemandService, never()).collectAll(any(LocalDate.class));
            verify(batchMetrics, never())
                    .recordCompletion(anyString(), anyLong(), anyLong(), anyLong(), anyLong());
            assertThat(chainSkipCount()).isZero();
        }
    }

    @Nested
    @DisplayName("C(t) 계산 불가 (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-006, AC-AM2-006(c))")
    class ConfirmedTradeDateUnavailable {

        @Test
        @DisplayName("계산 불가 — 수집 0회, 완료 스탬프 없음, 건너뜀 카운터 1 증가")
        void unavailable_skipsRunWithoutStampsAndCounts() {
            when(marketOpenGate.confirmedTradeDate()).thenReturn(Optional.empty());

            scheduler.collectDaily();

            verifyNoInteractions(collectionService, publisher, supplyDemandService, batchMetrics);
            assertThat(chainSkipCount()).isEqualTo(1.0);
        }
    }

    @Nested
    @DisplayName("collectDaily — 수집 흐름 (회귀: 일봉 수집·발행 보존)")
    class CollectDailyFlow {

        @Test
        @DisplayName("정상 흐름 — collect + publish + 수급 호출")
        void collectDaily_normalFlow_collectsAndPublishes() {
            // Arrange
            CollectionResult result = new CollectionResult(5, 5, 0);
            when(collectionService.collect(any(LocalDate.class))).thenReturn(result);

            // Act
            scheduler.collectDaily();

            // Assert
            verify(collectionService).collect(any(LocalDate.class));
            verify(publisher).publish(result, "domestic");
            verify(supplyDemandService).collectAll(any(LocalDate.class));
        }

        @Test
        @DisplayName("collect에서 예외 — 예외 흡수, publish 미호출, 그래도 수급은 트리거 (REQ-002)")
        void collectDaily_exceptionInCollect_absorbedNoPropagation() {
            // Arrange
            when(collectionService.collect(any(LocalDate.class)))
                    .thenThrow(new RuntimeException("수집 중 예외"));

            // Act — 예외가 전파되지 않아야 함
            assertThatCode(scheduler::collectDaily).doesNotThrowAnyException();

            // Assert — 일봉 실패가 수급을 막지 않음 (단계 간 독립)
            verify(publisher, never()).publish(any(), anyString());
            verify(supplyDemandService).collectAll(any(LocalDate.class));
        }
    }

    @Nested
    @DisplayName("collectDaily — 수급 인라인 체인 (AC-1 S1-1/S1-2/S1-3)")
    class SupplyInlineChain {

        @Test
        @DisplayName("일봉 발행 완료 후 수급 collectAll 1회 호출 (발행 → 수급 순서, S1-1)")
        void supplyCalledOnceAfterPublish() {
            CollectionResult result = new CollectionResult(5, 5, 0);
            when(collectionService.collect(any(LocalDate.class))).thenReturn(result);

            scheduler.collectDaily();

            // 발행 후 수급 호출 순서 검증
            InOrder inOrder = inOrder(publisher, supplyDemandService);
            inOrder.verify(publisher).publish(result, "domestic");
            inOrder.verify(supplyDemandService).collectAll(any(LocalDate.class));
        }

        @Test
        @DisplayName("수급 collectAll 예외 — 스케줄러 스레드로 전파되지 않음 (S1-3, REQ-003)")
        void supplyException_notPropagated() {
            CollectionResult result = new CollectionResult(5, 5, 0);
            when(collectionService.collect(any(LocalDate.class))).thenReturn(result);
            doThrow(new RuntimeException("수급 수집 실패"))
                    .when(supplyDemandService)
                    .collectAll(any(LocalDate.class));

            assertThatCode(scheduler::collectDaily).doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("collectDaily — 배치 계측 (REQ-OBSV-020/021)")
    class BatchMetricsRecording {

        @Test
        @DisplayName("일봉 수집 완료 후 batch=domestic-daily 집계 기록 (fail = attempted-succeeded-skipped)")
        void recordsBatchMetricsOnCompletion() {
            // Arrange — 100 시도, 90 성공, 5 스킵 → fail = 100-90-5 = 5
            CollectionResult result = new CollectionResult(100, 90, 5);
            when(collectionService.collect(any(LocalDate.class))).thenReturn(result);

            // Act
            scheduler.collectDaily();

            // Assert
            verify(batchMetrics).recordCompletion("domestic-daily", 100, 90, 5, 5);
        }

        @Test
        @DisplayName("일봉 수집 예외 시 배치 계측을 기록하지 않는다")
        void doesNotRecordOnException() {
            when(collectionService.collect(any(LocalDate.class)))
                    .thenThrow(new RuntimeException("수집 중 예외"));

            scheduler.collectDaily();

            verify(batchMetrics, never())
                    .recordCompletion(anyString(), anyLong(), anyLong(), anyLong(), anyLong());
        }
    }
}
