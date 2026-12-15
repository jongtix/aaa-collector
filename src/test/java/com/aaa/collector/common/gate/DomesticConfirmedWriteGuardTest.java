package com.aaa.collector.common.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName(
        "DomesticConfirmedWriteGuard — 국내 일봉·수급 저장 가드 (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-005/006)")
class DomesticConfirmedWriteGuardTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 화 12-15 07:00 KST — C = 월 12-14. */
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);

    private static final LocalDate C = LocalDate.of(2026, 12, 14);

    private static final Function<LocalDate, LocalDate> IDENTITY = Function.identity();

    private MarketOpenGate gate;
    private MeterRegistry registry;
    private DomesticConfirmedWriteGuard guard;

    private static Clock kstClock(String kstDateTime) {
        return Clock.fixed(LocalDateTime.parse(kstDateTime).atZone(KST).toInstant(), KST);
    }

    private double skipCount(String path) {
        Counter counter =
                registry.find(DomesticConfirmedWriteGuard.SKIP_COUNTER_NAME)
                        .tag("path", path)
                        .counter();
        return counter == null ? -1 : counter.count();
    }

    @BeforeEach
    void setUp() {
        gate = mock(MarketOpenGate.class);
        registry = new SimpleMeterRegistry();
        guard = new DomesticConfirmedWriteGuard(gate, kstClock("2026-12-15T07:00:00"), registry);
    }

    @Nested
    @DisplayName("retainConfirmed — 당일 가드 + 확정 가드")
    class RetainConfirmed {

        @Test
        @DisplayName("C−1·C 행만 남기고 C+1·오늘 행은 버린다")
        void keepsConfirmedRowsOnly() {
            // Arrange
            when(gate.confirmedTradeDate()).thenReturn(Optional.of(C));
            List<LocalDate> rows = List.of(C.minusDays(1), C, C.plusDays(1), TODAY);

            // Act
            List<LocalDate> kept =
                    guard.retainConfirmed(
                            rows, IDENTITY, C, DomesticConfirmedWriteGuard.PATH_CHAIN, "005930");

            // Assert
            assertThat(kept).containsExactly(C.minusDays(1), C);
        }

        @Test
        @DisplayName("C(t)가 오늘 이후를 가리켜도 오늘·미래 행은 저장하지 않는다(당일 가드 독립)")
        void todayGuardIndependentOfCeiling() {
            // Arrange — C 계산 결함을 흉내 낸 목: C = 내일
            when(gate.confirmedTradeDate()).thenReturn(Optional.of(TODAY.plusDays(1)));
            List<LocalDate> rows = List.of(TODAY.minusDays(1), TODAY, TODAY.plusDays(1));

            // Act
            List<LocalDate> kept =
                    guard.retainConfirmed(
                            rows,
                            IDENTITY,
                            TODAY.plusDays(1),
                            DomesticConfirmedWriteGuard.PATH_BACKFILL,
                            "005930");

            // Assert
            assertThat(kept).containsExactly(TODAY.minusDays(1));
        }

        @Test
        @DisplayName("상한 = min(조회 시점 C, 쓰기 시점 C) — 쓰기 시점 C가 더 늦어도 조회 시점 C를 넘는 행은 버린다")
        void ceilingIsMinOfFetchAndWrite() {
            // Arrange — 조회 시점 C = 금 12-11, 쓰기 시점 C = 월 12-14
            LocalDate friday = LocalDate.of(2026, 12, 11);
            when(gate.confirmedTradeDate()).thenReturn(Optional.of(C));

            // Act
            List<LocalDate> kept =
                    guard.retainConfirmed(
                            List.of(friday, C),
                            IDENTITY,
                            friday,
                            DomesticConfirmedWriteGuard.PATH_CHAIN,
                            "005930");

            // Assert
            assertThat(kept).containsExactly(friday);
        }

        @Test
        @DisplayName("상한 = min(조회 시점 C, 쓰기 시점 C) — 쓰기 시점 C가 더 이르면 쓰기 시점 C를 쓴다")
        void ceilingUsesWriteTimeWhenEarlier() {
            // Arrange — 쓰기 시점 캘린더가 바뀌어 C가 금 12-11로 내려간 경우
            LocalDate friday = LocalDate.of(2026, 12, 11);
            when(gate.confirmedTradeDate()).thenReturn(Optional.of(friday));

            // Act
            List<LocalDate> kept =
                    guard.retainConfirmed(
                            List.of(friday, C),
                            IDENTITY,
                            C,
                            DomesticConfirmedWriteGuard.PATH_CHAIN,
                            "005930");

            // Assert
            assertThat(kept).containsExactly(friday);
        }

        @Test
        @DisplayName("쓰기 시점 상한만 쓰는 오버로드 — 조회 시점 상한 없이 C(쓰기)·오늘로 거른다")
        void writeTimeOnlyOverload() {
            when(gate.confirmedTradeDate()).thenReturn(Optional.of(C));

            List<LocalDate> kept =
                    guard.retainConfirmed(
                            List.of(C, C.plusDays(1)),
                            IDENTITY,
                            DomesticConfirmedWriteGuard.PATH_BACKFILL,
                            "005930");

            assertThat(kept).containsExactly(C);
        }

        @Test
        @DisplayName("버릴 행이 없으면 입력 목록을 그대로 돌려준다")
        void nothingDiscarded() {
            when(gate.confirmedTradeDate()).thenReturn(Optional.of(C));
            List<LocalDate> rows = List.of(C.minusDays(2), C.minusDays(1));

            assertThat(
                            guard.retainConfirmed(
                                    rows,
                                    IDENTITY,
                                    C,
                                    DomesticConfirmedWriteGuard.PATH_CHAIN,
                                    "005930"))
                    .containsExactlyElementsOf(rows);
        }

        @Test
        @DisplayName("쓰기 시점 C 계산 불가 — 예외로 그 쓰기를 막고 건너뜀 카운터를 1 올린다")
        void writeTimeNotComputable_throwsAndCounts() {
            when(gate.confirmedTradeDate()).thenReturn(Optional.empty());

            assertThatThrownBy(
                            () ->
                                    guard.retainConfirmed(
                                            List.of(C),
                                            IDENTITY,
                                            C,
                                            DomesticConfirmedWriteGuard.PATH_BACKFILL,
                                            "005930"))
                    .isInstanceOf(ConfirmedTradeDateUnavailableException.class);
            assertThat(skipCount(DomesticConfirmedWriteGuard.PATH_BACKFILL)).isEqualTo(1.0);
        }
    }

    @Nested
    @DisplayName("requireCeiling — 조회 시점 상한")
    class RequireCeiling {

        @Test
        @DisplayName("계산 가능하면 C(t)를 돌려준다")
        void computable_returnsCeiling() {
            when(gate.confirmedTradeDate()).thenReturn(Optional.of(C));

            assertThat(guard.requireCeiling(DomesticConfirmedWriteGuard.PATH_CHAIN, "005930"))
                    .isEqualTo(C);
        }

        @Test
        @DisplayName("계산 불가 — 예외를 던지고 경로 라벨 카운터를 1 올린다")
        void notComputable_throwsAndCounts() {
            when(gate.confirmedTradeDate()).thenReturn(Optional.empty());

            assertThatThrownBy(
                            () ->
                                    guard.requireCeiling(
                                            DomesticConfirmedWriteGuard.PATH_CHAIN, "005930"))
                    .isInstanceOf(ConfirmedTradeDateUnavailableException.class);
            assertThat(skipCount(DomesticConfirmedWriteGuard.PATH_CHAIN)).isEqualTo(1.0);
            assertThat(skipCount(DomesticConfirmedWriteGuard.PATH_BACKFILL)).isZero();
        }
    }

    @Nested
    @DisplayName("건너뜀 카운터 (REQ-AM2-006)")
    class SkipCounter {

        @Test
        @DisplayName("기동 직후 건너뜀이 없어도 경로별 시계열이 값 0으로 노출된다")
        void registeredAtZeroOnStartup() {
            assertThat(skipCount(DomesticConfirmedWriteGuard.PATH_CHAIN)).isZero();
            assertThat(skipCount(DomesticConfirmedWriteGuard.PATH_BACKFILL)).isZero();
        }

        @Test
        @DisplayName("recordUnavailableSkip — 실행 단위 건너뜀을 경로 라벨로 센다")
        void recordUnavailableSkip_increments() {
            guard.recordUnavailableSkip(DomesticConfirmedWriteGuard.PATH_CHAIN);

            assertThat(skipCount(DomesticConfirmedWriteGuard.PATH_CHAIN)).isEqualTo(1.0);
        }
    }

    @Test
    @DisplayName("todayKst — 시계의 KST 날짜(시스템 기본 zone과 무관)")
    void todayKst_usesKst() {
        DomesticConfirmedWriteGuard utcGuard =
                new DomesticConfirmedWriteGuard(
                        gate,
                        Clock.fixed(
                                LocalDateTime.parse("2026-12-15T07:00:00").atZone(KST).toInstant(),
                                ZoneId.of("UTC")),
                        new SimpleMeterRegistry());

        assertThat(utcGuard.todayKst()).isEqualTo(TODAY);
    }
}
