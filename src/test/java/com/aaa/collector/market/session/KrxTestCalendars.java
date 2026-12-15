package com.aaa.collector.market.session;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * C(t) 테스트용 KRX 캘린더 픽스처 — 평일 개장·주말 휴장을 기본으로, 지정한 날짜는 휴장으로 바꾸거나 항목 자체를 뺀다.
 *
 * <p>불변 맵을 돌려준다(테스트 간 공유 상태 없음).
 */
final class KrxTestCalendars {

    /** 2026-12-10(목) ~ 12-21(월): 12-14(월)~12-18(금) 개장, 12-12·12-13·12-19·12-20 주말 휴장. */
    static final LocalDate DEC_FROM = LocalDate.of(2026, 12, 10);

    static final LocalDate DEC_TO = LocalDate.of(2026, 12, 21);

    private KrxTestCalendars() {}

    /** {@link #DEC_FROM} ~ {@link #DEC_TO} 평일 개장·주말 휴장 캘린더. */
    static Map<LocalDate, Boolean> december() {
        return weekdays(DEC_FROM, DEC_TO, Set.of(), Set.of());
    }

    /** {@link #december()}에서 {@code missing} 날짜의 항목만 뺀 캘린더(캘린더 값이 없는 날짜). */
    static Map<LocalDate, Boolean> decemberWithout(LocalDate missing) {
        return weekdays(DEC_FROM, DEC_TO, Set.of(missing), Set.of());
    }

    /**
     * {@code from} ~ {@code to} 평일 개장·주말 휴장 캘린더.
     *
     * @param missing 항목 자체를 넣지 않을 날짜
     * @param holidays 평일이지만 휴장으로 넣을 날짜
     */
    static Map<LocalDate, Boolean> weekdays(
            LocalDate from, LocalDate to, Set<LocalDate> missing, Set<LocalDate> holidays) {
        return from.datesUntil(to.plusDays(1))
                .filter(date -> !missing.contains(date))
                .collect(
                        Collectors.toUnmodifiableMap(
                                Function.identity(),
                                date -> !holidays.contains(date) && !isWeekend(date)));
    }

    /** {@code from} ~ {@code to} 전부 휴장으로 명시한 캘린더. */
    static Map<LocalDate, Boolean> allClosed(LocalDate from, LocalDate to) {
        return from.datesUntil(to.plusDays(1))
                .collect(Collectors.toUnmodifiableMap(Function.identity(), date -> Boolean.FALSE));
    }

    private static boolean isWeekend(LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        return dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY;
    }
}
