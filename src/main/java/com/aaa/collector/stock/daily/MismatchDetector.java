package com.aaa.collector.stock.daily;

import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.stock.DailyOhlcv;
import com.aaa.collector.stock.DailyOhlcvRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDate;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 일봉 OHLCV 불일치 탐지 컴포넌트 (REQ-OHLCV2-010,-011,-012,-020).
 *
 * <p>KIS 재조회값과 DB 저장값의 OHLC(시가·고가·저가·종가)를 비교하여 불일치 시 WARN 로그를 발산한다. 행 수정·삭제는 수행하지 않는다.
 *
 * <p>불일치 행마다 카운터 {@value #MISMATCH_COUNTER_NAME}을 경로 라벨({@code path=chain|backfill})별로 1씩
 * 올린다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-013). 일일 경로는 이미 저장된 행만 재조회해 비교하므로 정상 상태에서 0이고, 증가는 굳은 오염
 * 행이 있다는 뜻이다. 백필 경로는 과거 구간 재조회라 소음이 있을 수 있어 알림 대상에서 뺀다(P-2). 카운터는 기동 시 경로별로 0을 등록해 재시작 직후 첫 증가도
 * 관측된다.
 *
 * <p>volume/tradingValue는 비교 대상에서 제외한다. KRX는 장 마감 직후 잠정치를 제공하고 T+1에 최종 확정치로 소급 수정하므로, 21:00 KST 수집
 * 시점(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-001)의 volume도 구조적으로 확정치와 차이가 날 수 있다(19:00 수집 기준 실측 0~3%,
 * SPEC-COLLECTOR-SHORTSALE-VOLRATE-CORRECTION-001 M2). 이 오차는 OHLC 기반 가격 분석 및 LightGBM 예측에 유의미한 영향을
 * 주지 않는다.
 *
 * <p>REQ-INSERT-003: 검증 단계에서 생성된 {@link ParsedOhlcvRow}를 입력으로 받아 재파싱 없이 비교한다 (W-1 불변식).
 *
 * <p>이 컴포넌트를 별도 분리하는 이유: {@link DomesticDailyOhlcvCollectionService}의 PMD CouplingBetweenObjects
 * 임계값(20) 유지 — {@link DailyOhlcv} 타입 의존을 동일 패키지 내로 격리한다.
 */
@Slf4j
@Component
class MismatchDetector {

    /** 불일치 카운터 이름 — 저장값과 재조회값의 OHLC가 다른 행 수(REQ-AM2-013). */
    static final String MISMATCH_COUNTER_NAME = "aaa_collector_daily_ohlcv_mismatch_total";

    private static final String PATH_TAG = "path";

    private final DailyOhlcvRepository dailyOhlcvRepository;
    private final Counter chainMismatchCounter;
    private final Counter backfillMismatchCounter;

    /**
     * 생성자 — 경로별 불일치 카운터를 0으로 등록한다(REQ-AM2-013).
     *
     * @param dailyOhlcvRepository 저장값 조회 리포지토리
     * @param registry 불일치 카운터 등록 레지스트리
     */
    MismatchDetector(DailyOhlcvRepository dailyOhlcvRepository, MeterRegistry registry) {
        this.dailyOhlcvRepository = dailyOhlcvRepository;
        this.chainMismatchCounter =
                registerMismatchCounter(registry, DomesticConfirmedWriteGuard.PATH_CHAIN);
        this.backfillMismatchCounter =
                registerMismatchCounter(registry, DomesticConfirmedWriteGuard.PATH_BACKFILL);
    }

    /**
     * 주어진 종목·날짜 목록에 대해 DB 조회 후 응답 행과 비교하여 불일치를 로깅한다 (REQ-OHLCV2-010,-011).
     *
     * <p>N+1 방지: IN 절 단일 쿼리로 일괄 조회 (ADR-025 §한계).
     *
     * <p>REQ-INSERT-003: {@link ParsedOhlcvRow}에서 날짜·가격을 바로 사용 — 문자열 재파싱 없음.
     *
     * @param stockId 종목 PK
     * @param symbol KIS 종목코드 (로그 출력용)
     * @param path 경로 라벨({@link DomesticConfirmedWriteGuard#PATH_BACKFILL}이 아니면 {@link
     *     DomesticConfirmedWriteGuard#PATH_CHAIN}으로 센다)
     * @param rows 비교 대상 ParsedOhlcvRow 목록 (검증 단계에서 파싱 완료)
     */
    void detectAndLog(Long stockId, String symbol, String path, List<ParsedOhlcvRow> rows) {

        List<LocalDate> dates = rows.stream().map(ParsedOhlcvRow::tradeDate).toList();

        // @MX:NOTE: [AUTO] 불일치 탐지 — 종목별 일괄 조회 후 메모리 비교. BigDecimal은 compareTo 사용
        // @MX:REASON: BigDecimal equals는 scale 차이로 오탐 — 75000 vs 75000.0000 → compareTo==0이어야 일치
        List<DailyOhlcv> storedRows =
                dailyOhlcvRepository.findByStockIdAndTradeDateIn(stockId, dates);
        Counter mismatchCounter =
                DomesticConfirmedWriteGuard.PATH_BACKFILL.equals(path)
                        ? backfillMismatchCounter
                        : chainMismatchCounter;

        for (ParsedOhlcvRow row : rows) {
            for (DailyOhlcv stored : storedRows) {
                if (stored.getTradeDate().equals(row.tradeDate())) {
                    warnIfMismatch(symbol, row, stored, mismatchCounter);
                    break;
                }
            }
        }
    }

    private void warnIfMismatch(
            String symbol, ParsedOhlcvRow row, DailyOhlcv stored, Counter mismatchCounter) {
        boolean mismatch =
                stored.getOpenPrice().compareTo(row.open()) != 0
                        || stored.getHighPrice().compareTo(row.high()) != 0
                        || stored.getLowPrice().compareTo(row.low()) != 0
                        || stored.getClosePrice().compareTo(row.close()) != 0;

        if (mismatch) {
            mismatchCounter.increment();
            log.warn(
                    "[domestic-daily] 불일치 탐지 (가격) — symbol={}, date={}, "
                            + "stored=[open={}, high={}, low={}, close={}], "
                            + "refetched=[open={}, high={}, low={}, close={}]",
                    symbol,
                    row.tradeDate(),
                    stored.getOpenPrice(),
                    stored.getHighPrice(),
                    stored.getLowPrice(),
                    stored.getClosePrice(),
                    row.open(),
                    row.high(),
                    row.low(),
                    row.close());
        }
    }

    private static Counter registerMismatchCounter(MeterRegistry registry, String path) {
        return Counter.builder(MISMATCH_COUNTER_NAME)
                .description(
                        "국내 일봉 재조회에서 저장값과 OHLC가 다른 행 수"
                                + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-013)")
                .tag(PATH_TAG, path)
                .register(registry);
    }
}
