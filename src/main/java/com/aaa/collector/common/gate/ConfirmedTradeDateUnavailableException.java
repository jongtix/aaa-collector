package com.aaa.collector.common.gate;

import java.io.Serial;

/**
 * 국내 확정 거래일 상한 C(t)를 계산할 수 없어 국내 일봉·수급 쓰기를 막았음을 알린다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-006).
 *
 * <p>캘린더 미로드이거나 C(t)가 평가하는 날짜에 캘린더 값이 없을 때 {@link DomesticConfirmedWriteGuard}가 던진다. 백필은 이 예외를 윈도우
 * 오류로 받아 진행점을 바꾸지 않고 다음 회차에 재시도하고, 일일 체인은 그 종목을 skip으로 집계한다.
 */
public class ConfirmedTradeDateUnavailableException extends RuntimeException {

    @Serial private static final long serialVersionUID = 1L;

    /**
     * @param message 건너뛴 경로·대상을 담은 메시지
     */
    public ConfirmedTradeDateUnavailableException(String message) {
        super(message);
    }
}
