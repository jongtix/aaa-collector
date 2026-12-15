package com.aaa.collector.schedule.catchup;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * catch-up 레지스트리의 단위 항목 (SPEC-COLLECTOR-CATCHUP-001 T4).
 *
 * @param name 배치 단위명 (로깅용 식별자)
 * @param cron Spring cron 표현식 (6필드)
 * @param zone 타임존 문자열
 * @param freshness freshness 판정 방식 ({@link Freshness#INSTANT} 또는 {@link Freshness#DATE})
 * @param lastLoadSuppliers lastLoad 공급자 목록 — chain 단위는 여러 개, 단일 단위는 1개
 * @param trigger 배치 재실행 진입점
 * @param awaitsCalendar {@code true}면 기동 시 첫 KRX 캘린더 로드 시도가 끝난 뒤에 평가한다 — 국내 일봉 체인처럼 재실행이 확정 거래일 상한
 *     C(t)에 기대는 단위만 해당한다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-008)
 */
public record CatchUpUnit(
        String name,
        String cron,
        String zone,
        Freshness freshness,
        List<Supplier<Optional<LocalDateTime>>> lastLoadSuppliers,
        Runnable trigger,
        boolean awaitsCalendar) {

    /** 방어적 복사 — 외부 mutable list 노출 차단 (SpotBugs EI_EXPOSE_REP2). */
    public CatchUpUnit {
        lastLoadSuppliers = List.copyOf(lastLoadSuppliers);
    }

    /**
     * 캘린더 로드를 기다리지 않는 단위 — 국내 일봉 체인 외 모든 단위.
     *
     * @param name 배치 단위명
     * @param cron Spring cron 표현식
     * @param zone 타임존 문자열
     * @param freshness freshness 판정 방식
     * @param lastLoadSuppliers lastLoad 공급자 목록
     * @param trigger 배치 재실행 진입점
     */
    public CatchUpUnit(
            String name,
            String cron,
            String zone,
            Freshness freshness,
            List<Supplier<Optional<LocalDateTime>>> lastLoadSuppliers,
            Runnable trigger) {
        this(name, cron, zone, freshness, lastLoadSuppliers, trigger, false);
    }
}
