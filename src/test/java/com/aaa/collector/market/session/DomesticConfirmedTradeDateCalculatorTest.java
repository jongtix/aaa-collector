package com.aaa.collector.market.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@DisplayName("DomesticConfirmedTradeDateCalculator — 확정 거래일 상한 C(t) (SPEC-COLLECTOR-AFTERMKT-002)")
class DomesticConfirmedTradeDateCalculatorTest {

    private static final LocalTime RUN_TIME = LocalTime.of(7, 0);

    private static Optional<LocalDate> compute(String kstDateTime, Map<LocalDate, Boolean> cal) {
        return DomesticConfirmedTradeDateCalculator.compute(
                LocalDateTime.parse(kstDateTime), RUN_TIME, cal);
    }

    @Nested
    @DisplayName("AC-AM2-001 — 시각별 C(t) 표 (실행 시각 07:00)")
    class ScenarioTable {

        @ParameterizedTest(name = "{0} ({1}) → {2}")
        @CsvSource({
            "2026-12-15T02:00:00, 화 02:00, 2026-12-11",
            "2026-12-15T06:59:59, 화 06:59:59, 2026-12-11",
            "2026-12-15T07:00:00, 화 07:00, 2026-12-14",
            "2026-12-19T10:00:00, 토 10:00, 2026-12-17",
            "2026-12-20T22:00:00, 일 22:00, 2026-12-17",
            "2026-12-21T06:59:59, 월 06:59:59, 2026-12-17",
            "2026-12-21T07:00:00, 월 07:00, 2026-12-18"
        })
        void matchesAcceptanceTable(String kstDateTime, String label, String expected) {
            assertThat(compute(kstDateTime, KrxTestCalendars.december()))
                    .as(label)
                    .contains(LocalDate.parse(expected));
        }

        @Test
        @DisplayName("수요일 휴장 주 — 목 07:00이면 직전 개장일 화요일")
        void thursdayAfterWednesdayHoliday_returnsTuesday() {
            // Arrange — 12-21(월)·12-22(화) 개장, 12-23(수) 가상 휴장 H, 12-24(목) 개장
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.weekdays(
                            LocalDate.of(2026, 12, 21),
                            LocalDate.of(2026, 12, 24),
                            Set.of(),
                            Set.of(LocalDate.of(2026, 12, 23)));

            // Act & Assert
            assertThat(compute("2026-12-24T07:00:00", calendar))
                    .contains(LocalDate.of(2026, 12, 22));
        }

        @Test
        @DisplayName("실행 시각은 인자로 정해진다 — 실행 시각이 21:00이면 화 20:59는 아직 월요일 실행 기준")
        void runTimeIsParameter() {
            Optional<LocalDate> result =
                    DomesticConfirmedTradeDateCalculator.compute(
                            LocalDateTime.parse("2026-12-15T20:59:00"),
                            LocalTime.of(21, 0),
                            KrxTestCalendars.december());

            assertThat(result).contains(LocalDate.of(2026, 12, 11));
        }
    }

    @Nested
    @DisplayName("AC-AM2-006 — 캘린더 값이 없는 날짜를 평가하면 계산 불가 (REQ-AM2-006)")
    class NotComputable {

        @Test
        @DisplayName("(a) 캘린더 미로드(null) — 계산 불가")
        void calendarNotLoaded_isEmpty() {
            assertThat(compute("2026-12-19T10:00:00", null)).isEmpty();
        }

        @Test
        @DisplayName("(b) 토요일 12-19 항목만 빠짐 — 토 10:00은 계산 불가(토요일을 개장일로 보고 C=12-18을 내지 않는다)")
        void missingSaturday_isEmpty_notFridayFailOpen() {
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.decemberWithout(LocalDate.of(2026, 12, 19));

            assertThat(compute("2026-12-19T10:00:00", calendar)).isEmpty();
        }

        @Test
        @DisplayName("(c) 직전 개장일 탐색 구간의 평일(월 12-14) 누락 — 화 07:00은 계산 불가")
        void missingWeekdayInPriorOpenDaySearch_isEmpty() {
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.decemberWithout(LocalDate.of(2026, 12, 14));

            assertThat(compute("2026-12-15T07:00:00", calendar)).isEmpty();
        }

        @Test
        @DisplayName("실행일 탐색 구간의 날짜(일 12-20) 누락 — 일 22:00은 계산 불가")
        void missingDateInRunDaySearch_isEmpty() {
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.decemberWithout(LocalDate.of(2026, 12, 20));

            assertThat(compute("2026-12-20T22:00:00", calendar)).isEmpty();
        }

        @Test
        @DisplayName("평가하지 않는 날짜의 누락은 결과에 영향이 없다 — 토요일 누락이어도 화 07:00은 월요일")
        void missingDateOutsideEvaluation_doesNotMatter() {
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.decemberWithout(LocalDate.of(2026, 12, 19));

            assertThat(compute("2026-12-15T07:00:00", calendar))
                    .contains(LocalDate.of(2026, 12, 14));
        }

        @Test
        @DisplayName("탐색 상한 안에 개장일이 없으면 계산 불가 — 전부 휴장인 캘린더")
        void noOpenDayWithinLookback_isEmpty() {
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.allClosed(
                            LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));

            assertThat(compute("2026-12-31T10:00:00", calendar)).isEmpty();
        }
    }
}
