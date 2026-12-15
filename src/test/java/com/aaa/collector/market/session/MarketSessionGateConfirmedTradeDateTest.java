package com.aaa.collector.market.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.kis.websocket.KisMarketSchedule;
import com.aaa.collector.market.calendar.CalendarCode;
import com.aaa.collector.market.calendar.CalendarSource;
import com.aaa.collector.market.calendar.MarketCalendar;
import com.aaa.collector.market.calendar.MarketCalendarRepository;
import com.aaa.collector.market.calendar.NyseHolidayAlgorithm;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("MarketSessionGate — 확정 거래일 상한 C(t)와 국내 일봉 기대 시리즈 (SPEC-COLLECTOR-AFTERMKT-002)")
class MarketSessionGateConfirmedTradeDateTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private static final String DAILY_NAME = MarketSessionGate.EXPECTED_WATERMARK_DAILY_NAME;

    /** 12-10(목) ~ 12-21(월) KRX 캘린더 — 개장/휴장 값이 모두 명시돼 있다. */
    private static Map<LocalDate, Boolean> decemberCalendar() {
        return KrxTestCalendars.december();
    }

    private static Clock kstClock(String kstDateTime) {
        return Clock.fixed(LocalDateTime.parse(kstDateTime).atZone(KST).toInstant(), KST);
    }

    private static MarketSessionGate gate(MeterRegistry registry, Clock clock) {
        return new MarketSessionGate(
                registry,
                new KisMarketSchedule(clock),
                clock,
                mock(MarketCalendarRepository.class));
    }

    private static Gauge domesticDaily(MeterRegistry registry) {
        return registry.find(DAILY_NAME).tag("market", "domestic").gauge();
    }

    private static double kstMidnightEpoch(LocalDate date) {
        return date.atStartOfDay(KST).toEpochSecond();
    }

    @Nested
    @DisplayName("confirmedTradeDate() — MarketOpenGate 계약 (REQ-AM2-001)")
    class ConfirmedTradeDate {

        @Test
        @DisplayName("화 07:00 — 직전 개장일 월요일 12-14를 MarketOpenGate 인터페이스로 돌려준다")
        void tuesdayRun_returnsMonday() {
            MarketOpenGate gate = gate(new SimpleMeterRegistry(), kstClock("2026-12-15T07:00:00"));
            ((MarketSessionGate) gate).updateCalendar(decemberCalendar());

            assertThat(gate.confirmedTradeDate()).contains(LocalDate.of(2026, 12, 14));
        }

        @Test
        @DisplayName("캘린더 미로드 — 계산 불가(isOpenDay의 fail-open을 쓰지 않는다)")
        void calendarNotLoaded_isEmpty() {
            MarketSessionGate gate =
                    gate(new SimpleMeterRegistry(), kstClock("2026-12-15T07:00:00"));

            assertThat(gate.confirmedTradeDate()).isEmpty();
            assertThat(gate.isOpenDay(LocalDate.of(2026, 12, 19))).isTrue();
        }

        @Test
        @DisplayName("AC-AM2-006(b) — 캘린더 로드 후 토요일만 누락이면 토 10:00은 계산 불가")
        void missingSaturday_isEmpty() {
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.decemberWithout(LocalDate.of(2026, 12, 19));
            MarketSessionGate gate =
                    gate(new SimpleMeterRegistry(), kstClock("2026-12-19T10:00:00"));
            gate.updateCalendar(calendar);

            assertThat(gate.confirmedTradeDate()).isEmpty();
        }
    }

    @Nested
    @DisplayName(
            "AC-AM2-009 — 국내 일봉 기대 시리즈 aaa_collector_expected_watermark_daily_seconds{market=domestic}")
    class DomesticDailyExpectedSeries {

        @Test
        @DisplayName("메트릭 이름은 미국 일봉 전용 기대 게이지와 같다")
        void sameMetricNameAsOverseasDailySeries() {
            assertThat(MarketSessionGate.EXPECTED_WATERMARK_DAILY_NAME)
                    .isEqualTo(UsMarketSessionGate.EXPECTED_WATERMARK_DAILY_NAME);
        }

        @Test
        @DisplayName("12-15 06:59 → 12-11 KST 자정 epoch")
        void at0659_isPriorFriday() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            gate(registry, kstClock("2026-12-15T06:59:00")).updateCalendar(decemberCalendar());

            assertThat(domesticDaily(registry).value())
                    .isEqualTo(kstMidnightEpoch(LocalDate.of(2026, 12, 11)));
        }

        @Test
        @DisplayName("12-15 07:00 → 12-14 KST 자정 epoch")
        void at0700_isMonday() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            gate(registry, kstClock("2026-12-15T07:00:00")).updateCalendar(decemberCalendar());

            assertThat(domesticDaily(registry).value())
                    .isEqualTo(kstMidnightEpoch(LocalDate.of(2026, 12, 14)));
        }

        @Test
        @DisplayName("캘린더 미로드 상태에서는 시리즈가 없다")
        void calendarNotLoaded_seriesAbsent() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            gate(registry, kstClock("2026-12-15T07:00:00"));

            assertThat(domesticDaily(registry)).isNull();
        }

        @Test
        @DisplayName("AC-AM2-006(c) — 캘린더는 로드됐지만 평가 날짜(월 12-14)가 빠지면 시리즈가 없다")
        void calendarLoadedButNotComputable_seriesAbsent() {
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.decemberWithout(LocalDate.of(2026, 12, 14));
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            gate(registry, kstClock("2026-12-15T07:00:00")).updateCalendar(calendar);

            assertThat(domesticDaily(registry)).isNull();
        }

        @Test
        @DisplayName("시각이 흘러 계산 가능 여부가 바뀌면 동기화 때 시리즈가 사라졌다가 다시 생긴다")
        void syncFollowsComputabilityOverTime() {
            // Arrange — 토요일 12-19 누락. 금 10:00은 계산 가능(토요일을 평가하지 않음)
            Map<LocalDate, Boolean> calendar =
                    KrxTestCalendars.decemberWithout(LocalDate.of(2026, 12, 19));
            AtomicReference<Instant> now =
                    new AtomicReference<>(
                            LocalDateTime.parse("2026-12-18T10:00:00").atZone(KST).toInstant());
            Clock clock = mock(Clock.class);
            when(clock.getZone()).thenReturn(KST);
            when(clock.instant()).thenAnswer(invocation -> now.get());
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            MarketSessionGate gate = gate(registry, clock);
            gate.updateCalendar(calendar);
            assertThat(domesticDaily(registry)).isNotNull();

            // Act — 토 10:00: 토요일을 평가해야 하므로 계산 불가
            now.set(LocalDateTime.parse("2026-12-19T10:00:00").atZone(KST).toInstant());
            gate.syncDomesticDailyExpectedWatermark();

            // Assert
            assertThat(domesticDaily(registry)).isNull();

            // Act — 다음 주 월 07:00: 실행일 = 월(12-21), 직전 개장일 탐색이 일·토를 거치므로 여전히 계산 불가
            now.set(LocalDateTime.parse("2026-12-21T07:00:00").atZone(KST).toInstant());
            gate.syncDomesticDailyExpectedWatermark();
            assertThat(domesticDaily(registry)).isNull();

            // Act — 금 12-18 23:00으로 되돌리면 다시 계산 가능
            now.set(LocalDateTime.parse("2026-12-18T23:00:00").atZone(KST).toInstant());
            gate.syncDomesticDailyExpectedWatermark();
            assertThat(domesticDaily(registry).value())
                    .isEqualTo(kstMidnightEpoch(LocalDate.of(2026, 12, 17)));
        }

        @Test
        @DisplayName("동기화 주기 cron은 매분이다")
        void syncCronIsEveryMinute() {
            assertThat(MarketSessionGate.DAILY_EXPECTED_SYNC_CRON).isEqualTo("0 * * * * *");
        }

        @Test
        @DisplayName(
                "같은 레지스트리에서 market=overseas 시리즈는 그대로이고, 두 시장 시리즈가 /actuator/prometheus에 함께 노출된다")
        void coexistsWithOverseasSeries_overseasValueUnchanged() {
            // Arrange — 2026-07-06(월) 17:00 ET = 07-07 06:00 KST. 미국 7/3(금) 휴장
            Instant instant = Instant.parse("2026-07-06T21:00:00Z");
            Clock clock = Clock.fixed(instant, KST);
            PrometheusMeterRegistry registry =
                    new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
            UsMarketSessionGate usGate =
                    new UsMarketSessionGate(
                            registry,
                            new KisMarketSchedule(clock),
                            clock,
                            new UsMarketProperties(),
                            nyseRepositoryStub());
            usGate.init();
            Map<LocalDate, Boolean> krx =
                    KrxTestCalendars.weekdays(
                            LocalDate.of(2026, 6, 30),
                            LocalDate.of(2026, 7, 7),
                            Set.of(),
                            Set.of());
            gate(registry, clock).updateCalendar(krx);

            // Act
            String scraped = registry.scrape();

            // Assert — 미국 값은 기존 기대값(직전 개장일 07-02) 그대로
            Gauge overseas = registry.find(DAILY_NAME).tag("market", "overseas").gauge();
            assertThat(overseas.value()).isEqualTo(kstMidnightEpoch(LocalDate.of(2026, 7, 2)));
            // 국내: 07-07(화) 06:00 KST → 실행일 = 07-06(월) → C = 07-03(금)
            assertThat(domesticDaily(registry).value())
                    .isEqualTo(kstMidnightEpoch(LocalDate.of(2026, 7, 3)));
            assertThat(scraped)
                    .contains(DAILY_NAME + "{market=\"domestic\"}")
                    .contains(DAILY_NAME + "{market=\"overseas\"}");
        }
    }

    @Nested
    @DisplayName("AC-AM2-010 — 공유 게이지는 체인 실행 시각과 분리된 21:00 기준을 유지한다 (REQ-AM2-010)")
    class SharedGaugeSeparated {

        private final LocalDate openDay = LocalDate.of(2026, 12, 15);
        private final LocalDate priorOpenDay = LocalDate.of(2026, 12, 14);

        private MarketSessionGate gateAt(LocalTime kstTime, LocalTime runTime) {
            Clock clock = Clock.fixed(openDay.atTime(kstTime).atZone(KST).toInstant(), KST);
            MarketSessionGate gate =
                    new MarketSessionGate(
                            new SimpleMeterRegistry(),
                            new KisMarketSchedule(clock),
                            clock,
                            mock(MarketCalendarRepository.class),
                            runTime);
            gate.updateCalendar(decemberCalendar());
            return gate;
        }

        @Test
        @DisplayName("실행 시각을 07:00·21:00·13:37로 바꿔도 공유 게이지는 20:59 → 직전 개장일, 21:00 → 당일이다")
        void sharedGaugeIndependentOfRunTime() {
            for (LocalTime runTime :
                    List.of(LocalTime.of(7, 0), LocalTime.of(21, 0), LocalTime.of(13, 37))) {
                assertThat(gateAt(LocalTime.of(20, 59), runTime).computeExpectedTradeDate())
                        .as("runTime=%s 20:59", runTime)
                        .isEqualTo(priorOpenDay);
                assertThat(gateAt(LocalTime.of(21, 0), runTime).computeExpectedTradeDate())
                        .as("runTime=%s 21:00", runTime)
                        .isEqualTo(openDay);
            }
        }

        @Test
        @DisplayName("실행 시각은 C(t)에만 적용된다 — 같은 07:00이라도 실행 시각 13:37이면 C는 아직 금요일")
        void runTimeAppliesToConfirmedTradeDateOnly() {
            assertThat(gateAt(LocalTime.of(7, 0), LocalTime.of(7, 0)).confirmedTradeDate())
                    .contains(LocalDate.of(2026, 12, 14));
            assertThat(gateAt(LocalTime.of(7, 0), LocalTime.of(13, 37)).confirmedTradeDate())
                    .contains(LocalDate.of(2026, 12, 11));
        }

        @Test
        @DisplayName("기본 생성자(프로덕션) — 07:00 경계에서 공유 게이지는 움직이지 않고 C(t)만 움직인다")
        void productionConstructor_only_confirmedTradeDateMovesAt0700() {
            SimpleMeterRegistry registry0659 = new SimpleMeterRegistry();
            MarketSessionGate at0659 = gate(registry0659, kstClock("2026-12-15T06:59:00"));
            at0659.updateCalendar(decemberCalendar());
            SimpleMeterRegistry registry0700 = new SimpleMeterRegistry();
            MarketSessionGate at0700 = gate(registry0700, kstClock("2026-12-15T07:00:00"));
            at0700.updateCalendar(decemberCalendar());

            assertThat(at0659.computeExpectedTradeDate()).isEqualTo(priorOpenDay);
            assertThat(at0700.computeExpectedTradeDate()).isEqualTo(priorOpenDay);
            assertThat(at0659.confirmedTradeDate()).contains(LocalDate.of(2026, 12, 11));
            assertThat(at0700.confirmedTradeDate()).contains(LocalDate.of(2026, 12, 14));
        }
    }

    /** NYSE 관측 휴장일을 {@code is_open=false} 행으로 돌려주는 리포지토리 스텁. */
    private static MarketCalendarRepository nyseRepositoryStub() {
        MarketCalendarRepository repo = mock(MarketCalendarRepository.class);
        when(repo.findByCalendarCodeAndCalDateBetween(eq(CalendarCode.NYSE), any(), any()))
                .thenAnswer(
                        invocation -> {
                            LocalDate start = invocation.getArgument(1);
                            LocalDate end = invocation.getArgument(2);
                            List<MarketCalendar> rows = new ArrayList<>();
                            for (int y = start.getYear(); y <= end.getYear(); y++) {
                                for (LocalDate d :
                                        NyseHolidayAlgorithm.computeObservedHolidays(y)) {
                                    rows.add(
                                            MarketCalendar.builder()
                                                    .calendarCode(CalendarCode.NYSE)
                                                    .calDate(d)
                                                    .open(false)
                                                    .source(CalendarSource.ALGORITHM)
                                                    .build());
                                }
                            }
                            return rows;
                        });
        return repo;
    }

    @Nested
    @DisplayName("첫 캘린더 로드 시도 대기 (REQ-AM2-008)")
    class FirstCalendarLoadAttempt {

        @Test
        @DisplayName("시도 종료 전 — 상한까지 기다린 뒤 false")
        void notFinished_timesOutFalse() {
            MarketSessionGate gate =
                    gate(new SimpleMeterRegistry(), kstClock("2026-12-15T07:05:01"));

            assertThat(gate.awaitFirstCalendarLoadAttempt(Duration.ofMillis(20))).isFalse();
        }

        @Test
        @DisplayName("시도 종료(캘린더 미로드 포함) 뒤 — 즉시 true")
        void finished_returnsTrueEvenWithoutCalendar() {
            MarketSessionGate gate =
                    gate(new SimpleMeterRegistry(), kstClock("2026-12-15T07:05:01"));

            gate.markCalendarLoadAttemptFinished();

            assertThat(gate.awaitFirstCalendarLoadAttempt(Duration.ofSeconds(5))).isTrue();
            assertThat(gate.confirmedTradeDate()).isEmpty();
        }

        @Test
        @DisplayName("대기 중 인터럽트 — false를 돌려주고 인터럽트 플래그를 복원한다")
        void interrupted_returnsFalseAndRestoresFlag() throws InterruptedException {
            // Arrange — 테스트 스레드의 인터럽트 상태를 건드리지 않도록 별도 스레드에서 대기한다
            MarketSessionGate gate =
                    gate(new SimpleMeterRegistry(), kstClock("2026-12-15T07:05:01"));
            AtomicBoolean awaited = new AtomicBoolean(true);
            AtomicBoolean flagRestored = new AtomicBoolean(false);
            Thread waiter =
                    new Thread(
                            () -> {
                                Thread.currentThread().interrupt();
                                awaited.set(
                                        gate.awaitFirstCalendarLoadAttempt(Duration.ofSeconds(5)));
                                flagRestored.set(Thread.currentThread().isInterrupted());
                            });

            // Act
            waiter.start();
            waiter.join(5_000L);

            // Assert
            assertThat(awaited).isFalse();
            assertThat(flagRestored).isTrue();
        }
    }
}
