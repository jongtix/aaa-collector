package com.aaa.collector.stock.daily;

import static org.mockito.Mockito.mock;

import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.kis.gate.GuardedKisExecutor;
import com.aaa.collector.kis.gate.KeyLeaseRegistry;
import com.aaa.collector.stock.StockRepository;

/**
 * 다른 패키지 테스트가 실제 {@link DomesticDailyOhlcvCollectionService}를 조립할 때 쓰는 도우미 — 불일치 탐지기({@code
 * MismatchDetector})가 패키지 전용이라 이 패키지에서 목으로 채운다.
 */
public final class DomesticDailyOhlcvServiceFixtures {

    private DomesticDailyOhlcvServiceFixtures() {}

    /**
     * KIS 게이트·인서터·저장 가드만 실제 테스트가 지정하고 나머지는 목으로 채운 서비스.
     *
     * @param kis KIS 게이트(목)
     * @param inserter 일봉 인서터(목)
     * @param guard 저장 가드
     * @return 서비스
     */
    public static DomesticDailyOhlcvCollectionService withGuard(
            GuardedKisExecutor kis,
            WarningCountingOhlcvInserter inserter,
            DomesticConfirmedWriteGuard guard) {
        return new DomesticDailyOhlcvCollectionService(
                mock(StockRepository.class),
                kis,
                mock(KeyLeaseRegistry.class),
                mock(MismatchDetector.class),
                inserter,
                guard);
    }
}
