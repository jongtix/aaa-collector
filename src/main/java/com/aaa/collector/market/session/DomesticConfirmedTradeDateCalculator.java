package com.aaa.collector.market.session;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Map;
import java.util.Optional;

/**
 * 국내 일봉 확정 거래일 상한 C(t) 계산 (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-001/006).
 *
 * <p>정의: 실행 시각 T(R)이 지난(T(R) ≤ t) 가장 최근 KRX 개장일 R*의 직전 KRX 개장일. 복귀(애프터마켓 종가 → 정규장 종가)가 실행 시각보다 앞선다면
 * C(t) 이하의 봉은 모두 복귀 후 값이므로, C(t)는 "지금 저장해도 되는 가장 늦은 거래일"이다.
 *
 * <p><b>모르는 날짜는 실패로 본다.</b> R*를 찾으려 t부터, C를 찾으려 R*부터 거꾸로 날짜를 평가하는데, 그중 하나라도 캘린더에 개장/휴장 값이 없으면(캘린더
 * 미로드 포함) 계산 불가({@link Optional#empty()})다. {@code isOpenDay}의 fail-open(모르는 날 = 개장)을 쓰면 빠진 토요일이
 * 실행일로 잡혀 주말 백필이 복귀 전 금요일 봉을 굳힌다(REQ-AM2-006).
 *
 * <p>상태가 없는 순수 계산이다 — 캘린더와 실행 시각은 호출자({@link MarketSessionGate})가 넘긴다.
 */
// @MX:NOTE: [AUTO] 국내 확정 거래일 상한 C(t)의 유일한 계산 지점(REQ-AM2-001).
// 외부 소비자는 MarketOpenGate#confirmedTradeDate로만 읽는다 — 벽시계로 확정일을 따로 정하면 미확정 봉이 저장된다.
// @MX:SPEC: SPEC-COLLECTOR-AFTERMKT-002
final class DomesticConfirmedTradeDateCalculator {

    /** 개장일 후방 탐색 상한(일) — 게이트 캐시 하한(오늘−14)을 넘는 안전 마진. 넘으면 계산 불가로 본다. */
    static final int MAX_LOOKBACK_DAYS = 20;

    private DomesticConfirmedTradeDateCalculator() {}

    /**
     * 시각 {@code kstNow}의 확정 거래일 상한 C(t)를 계산한다.
     *
     * @param kstNow 기준 시각(KST 벽시계)
     * @param runTime 실행 시각 T(R)(KST) — 모든 실행일에 같은 값
     * @param calendar KRX 캘린더(날짜 → 개장 여부). {@code null}이면 미로드
     * @return C(t). 평가한 날짜 중 캘린더 값이 없는 날이 있거나 탐색 상한 안에 개장일이 없으면 {@link Optional#empty()}
     */
    static Optional<LocalDate> compute(
            LocalDateTime kstNow, LocalTime runTime, Map<LocalDate, Boolean> calendar) {
        if (calendar == null) {
            return Optional.empty();
        }
        LocalDate runDaySearchStart =
                kstNow.toLocalTime().isBefore(runTime)
                        ? kstNow.toLocalDate().minusDays(1)
                        : kstNow.toLocalDate();
        return latestOpenDayOnOrBefore(runDaySearchStart, calendar)
                .flatMap(runDay -> latestOpenDayOnOrBefore(runDay.minusDays(1), calendar));
    }

    /** {@code start}부터 거꾸로 첫 개장일을 찾는다. 캘린더 값이 없는 날을 만나면 즉시 계산 불가. */
    private static Optional<LocalDate> latestOpenDayOnOrBefore(
            LocalDate start, Map<LocalDate, Boolean> calendar) {
        LocalDate candidate = start;
        for (int i = 0; i < MAX_LOOKBACK_DAYS; i++) {
            Boolean open = calendar.get(candidate);
            if (open == null) {
                return Optional.empty();
            }
            if (open) {
                return Optional.of(candidate);
            }
            candidate = candidate.minusDays(1);
        }
        return Optional.empty();
    }
}
