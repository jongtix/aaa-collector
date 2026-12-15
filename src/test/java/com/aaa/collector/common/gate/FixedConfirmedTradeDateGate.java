package com.aaa.collector.common.gate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 테스트용 {@link MarketOpenGate} — C(t)를 고정값(또는 계산 불가)으로 돌려주고 모든 날짜를 개장일로 본다.
 *
 * <p>Mockito strict stubbing 없이 저장 가드({@link DomesticConfirmedWriteGuard})를 실제 객체로 조립하려고 둔다.
 */
public final class FixedConfirmedTradeDateGate implements MarketOpenGate {

    private final AtomicReference<LocalDate> ceiling = new AtomicReference<>();

    /**
     * @param confirmedTradeDate C(t) — {@code null}이면 계산 불가
     */
    public FixedConfirmedTradeDateGate(LocalDate confirmedTradeDate) {
        ceiling.set(confirmedTradeDate);
    }

    /**
     * C(t)를 바꾼다 — 조회 시점과 쓰기 시점의 C가 다른 경우를 흉내 낸다.
     *
     * @param confirmedTradeDate 새 C(t) — {@code null}이면 계산 불가
     */
    public void setConfirmedTradeDate(LocalDate confirmedTradeDate) {
        ceiling.set(confirmedTradeDate);
    }

    @Override
    public boolean isOpenDay(LocalDate date) {
        return true;
    }

    @Override
    public boolean isMarketOpenNow() {
        return false;
    }

    @Override
    public Optional<Boolean> isOpenDayStrict(LocalDate date) {
        return Optional.of(Boolean.TRUE);
    }

    @Override
    public Optional<LocalDate> confirmedTradeDate() {
        return Optional.ofNullable(ceiling.get());
    }

    @Override
    public boolean awaitFirstCalendarLoadAttempt(Duration timeout) {
        return true;
    }
}
