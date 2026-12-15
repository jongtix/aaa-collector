package com.aaa.collector.common.gate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Optional;

/**
 * 국내 시장 개장일·장중 판정 인터페이스.
 *
 * <p>구현체({@code MarketSessionGate})는 KIS 캘린더를 참조하며, 미로드·날짜 없음 상황에서는 안전 방향인 {@code true}를 반환한다 —
 * stale 캘린더가 수집을 부당하게 억제하지 않도록. 예외: {@link #confirmedTradeDate()}는 미확정 봉 저장을 막는 상한이라 모르는 날짜를 계산 불가로
 * 본다(fail-closed).
 *
 * <p>이 인터페이스를 {@code common} 패키지에 두어 {@code stock}·{@code kis} 슬라이스가 {@code market} 슬라이스에 직접 의존하지
 * 않고 게이트를 참조할 수 있도록 한다 (ArchUnit 순환 의존성 방지, CR-01).
 */
public interface MarketOpenGate {

    /**
     * 지정 날짜가 KIS 캘린더 기준 개장일인지 반환한다.
     *
     * @param date 판정할 날짜 (KST)
     * @return 개장일이면 {@code true}, 휴장일이면 {@code false}
     */
    boolean isOpenDay(LocalDate date);

    /**
     * 현재 시각 기준 국내 장이 열려 있는지 반환한다.
     *
     * <p>boot-unset(캘린더 미로드) 시 schedule-only(시간·요일만)로 판정한다(fail-open). 이는 부팅 시점 복구 로직의 수용된
     * 트레이드오프다(REQ-WSREC-030).
     *
     * <p>이 메서드를 {@code common.gate} 인터페이스에 선언하여 {@code kis} 슬라이스가 {@code market} 슬라이스를 직접 의존하지 않도록
     * 한다 (ArchUnit 순환 의존성 방지 — CR-01, SPEC-COLLECTOR-WS-RECOVERY-001).
     *
     * @return 장중이면 {@code true}, 장외·주말·휴장이면 {@code false}
     */
    boolean isMarketOpenNow();

    /**
     * {@code market_calendar}(KRX) 전체 시딩 범위(1985~오늘+20)를 검증 전용으로 조회한다(SPEC-COLLECTOR-CALENDAR-001
     * REQ-CAL-032/-038, TASK-009).
     *
     * <p>{@link #isOpenDay(LocalDate)}와 달리 게이트 캐시(REQ-CAL-036 — 오늘−14~오늘+20 좁은 범위)가 아니라 리포지토리를 직접
     * 조회하며, fail-open을 적용하지 않는다 — 값이 없으면 "모름"({@link Optional#empty()})을 명시적으로 반환한다. 과거 정확도가 필요한 신규
     * 소비처(예: 후속 SPEC의 {@code CoveredRangeService} 개정)만 이 메서드를 사용해야 한다 — 기존 {@link
     * #isOpenDay(LocalDate)}는 이 목적으로 재활용하지 않는다(REQ-CAL-038).
     *
     * @param date 판정할 날짜(제한 없음 — 게이트 캐시 범위 밖도 조회 가능)
     * @return 행이 있으면 {@code Optional.of(is_open)}, 없으면 {@link Optional#empty()}("모름")
     */
    @SuppressWarnings("PMD.LinguisticNaming") // REQ-CAL-032가 명시한 이름 — Optional<Boolean> 반환은 의도된 계약
    Optional<Boolean> isOpenDayStrict(LocalDate date);

    /**
     * 현재 시각의 국내 일봉 확정 거래일 상한 C(t)를 반환한다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-001/006).
     *
     * <p>C(t) = 실행 시각 T(R)이 지난 가장 최근 KRX 개장일의 직전 개장일 — "지금 저장해도 되는 가장 늦은 거래일"이다. 국내 일봉·수급의 대상일, 저장
     * 상한, 백필 캡·anchor는 모두 이 값을 쓴다. {@link #isOpenDay(LocalDate)}와 달리 fail-open이 아니다 — 평가한 날짜 중 캘린더
     * 값이 없는 날이 있으면(캘린더 미로드 포함) {@link Optional#empty()}("계산 불가")를 돌려주고, 호출자는 그 실행의 국내 쓰기를 하지 않아야
     * 한다.
     *
     * <p>조회 시점과 쓰기 시점이 다른 경로는 이 메서드를 두 시점에 각각 불러 작은 값을 상한으로 쓴다(REQ-AM2-005).
     *
     * @return C(t). 계산 불가면 {@link Optional#empty()}
     */
    // @MX:ANCHOR: [AUTO] 국내 확정 거래일 상한 C(t) 공개 진입점 — 일일 체인·캐치업·백필 캡·anchor·커버리지가 수렴(fan_in 예상 ≥ 3)
    // @MX:REASON: SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-001 — 소비자마다 벽시계로 확정일을 정하면 미확정 봉이 굳는다
    Optional<LocalDate> confirmedTradeDate();

    /**
     * 기동 시 첫 KRX 캘린더 로드 시도가 끝날 때까지 최대 {@code timeout} 동안 기다린다(SPEC-COLLECTOR-AFTERMKT-002
     * REQ-AM2-008).
     *
     * <p>"끝남"은 성공이 아니라 시도의 종료다 — 로드가 실패해도 시도가 끝나면 {@code true}를 돌려준다. 캐치업과 캘린더 로드는 둘 다 {@code
     * ApplicationReadyEvent} 리스너라 순서가 정해져 있지 않으므로, 국내 체인 재실행은 이 대기 뒤에 C(t)를 평가한다.
     *
     * @param timeout 대기 상한
     * @return 상한 안에 첫 로드 시도가 끝났으면 {@code true}, 시간을 넘겼거나 인터럽트되면 {@code false}
     */
    boolean awaitFirstCalendarLoadAttempt(Duration timeout);
}
