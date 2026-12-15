package com.aaa.collector.common.gate;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

/** 테스트용 {@link DomesticConfirmedWriteGuard} 조립 도우미. */
public final class ConfirmedWriteGuardFixtures {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 기본 시각 — 2026-12-15(화) 07:00 KST. */
    public static final LocalDateTime DEFAULT_NOW = LocalDateTime.of(2026, 12, 15, 7, 0);

    /** 기본 상한 C(t) — 2026-12-14(월). */
    public static final LocalDate DEFAULT_CEILING = LocalDate.of(2026, 12, 14);

    private ConfirmedWriteGuardFixtures() {}

    /**
     * 기존 테스트의 과거 거래일을 모두 통과시키는 가드 — C = {@link #DEFAULT_CEILING}, 오늘 = {@link #DEFAULT_NOW}.
     *
     * @return 가드
     */
    public static DomesticConfirmedWriteGuard permissive() {
        return of(new FixedConfirmedTradeDateGate(DEFAULT_CEILING), DEFAULT_NOW);
    }

    /**
     * 지정한 게이트와 KST 시각으로 가드를 조립한다.
     *
     * @param gate C(t) 공급 게이트
     * @param kstNow 오늘(KST) 판정 시각
     * @return 가드
     */
    public static DomesticConfirmedWriteGuard of(MarketOpenGate gate, LocalDateTime kstNow) {
        return new DomesticConfirmedWriteGuard(
                gate, Clock.fixed(kstNow.atZone(KST).toInstant(), KST), new SimpleMeterRegistry());
    }
}
