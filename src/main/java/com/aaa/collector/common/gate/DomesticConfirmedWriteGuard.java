package com.aaa.collector.common.gate;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 국내 일봉·수급 저장 가드 — 당일 행과 확정 거래일 상한 C(t)보다 늦은 행을 저장하지 않는다(SPEC-COLLECTOR-AFTERMKT-002
 * REQ-AM2-005/006).
 *
 * <p>두 겹으로 막는다.
 *
 * <ol>
 *   <li><b>당일 가드</b>(D-2): 거래일 ≥ 오늘(KST)인 행은 어떤 경우에도 버린다. C(t) 계산에 결함이 있어도 독립적으로 막는다.
 *   <li><b>확정 가드</b>: 거래일 &gt; min(조회 시점 C, 쓰기 시점 C)인 행을 버린다. 07:00 이전에 조회하고 07:00 이후에 쓰는 경로가 생겨도
 *       복귀 전 값이 통과하지 않게 한다.
 * </ol>
 *
 * <p>C(t)를 계산할 수 없으면(캘린더 미로드·평가 날짜 누락) 그 쓰기를 {@link ConfirmedTradeDateUnavailableException}으로 막고
 * 건너뜀 카운터 {@value #SKIP_COUNTER_NAME}을 올린다 — {@code isOpenDay}의 fail-open을 쓰면 미확정 봉을 굳히는
 * 방향이라서다(P-1). 카운터는 기동 시 경로별로 0을 등록해 재시작 직후 첫 증가도 관측된다.
 *
 * <p>적용 범위는 {@code daily_ohlcv}(국내 종목)·{@code investor_trend}·{@code short_sale_domestic}의 서비스 쓰기
 * 지점뿐이다. 인서터 공통 지점에 걸면 같은 인서터를 쓰는 업종지수 경로(17:05)까지 막히므로 걸지 않는다(D-OQ-6).
 */
// @MX:ANCHOR: [AUTO] 국내 일봉·수급 저장 가드 — 일일 체인·캐치업·백필 persist·갭 워크 쓰기가 모두 이 지점을 지난다
// @MX:REASON: SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-005 — 경로마다 상한을 따로 두면 복귀 전 봉이 한 경로로 새어 굳는다
// @MX:SPEC: SPEC-COLLECTOR-AFTERMKT-002
@Slf4j
@Component
public class DomesticConfirmedWriteGuard {

    /** 건너뜀 카운터 이름 — C(t) 계산 불가로 국내 쓰기를 막은 횟수(REQ-AM2-006). */
    public static final String SKIP_COUNTER_NAME =
            "aaa_collector_domestic_confirmed_date_skip_total";

    /**
     * 저장 가드와 백필 캡·초기 anchor(C(t))가 적용되는 {@code data_table} — 애프터마켓 복귀 영향을 받는 세
     * 테이블(REQ-AM2-005/007). {@code credit_balance}는 영향이 없어 제외한다.
     */
    public static final Set<String> GUARDED_DATA_TABLES =
            Set.of("daily_ohlcv", "investor_trend", "short_sale_domestic");

    /** 경로 라벨 — 일일 체인(캐치업 재실행 포함). */
    public static final String PATH_CHAIN = "chain";

    /** 경로 라벨 — 백필 윈도우 persist·갭 워크. */
    public static final String PATH_BACKFILL = "backfill";

    private static final String PATH_TAG = "path";

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final MarketOpenGate marketOpenGate;
    private final Clock clock;
    private final Counter chainSkipCounter;
    private final Counter backfillSkipCounter;

    /**
     * 생성자 — 경로별 건너뜀 카운터를 0으로 등록한다(REQ-AM2-006).
     *
     * @param marketOpenGate C(t) 계산 진입점
     * @param clock 당일 가드용 시계
     * @param registry 건너뜀 카운터 등록 레지스트리
     */
    public DomesticConfirmedWriteGuard(
            MarketOpenGate marketOpenGate, Clock clock, MeterRegistry registry) {
        this.marketOpenGate = marketOpenGate;
        this.clock = clock;
        this.chainSkipCounter = registerSkipCounter(registry, PATH_CHAIN);
        this.backfillSkipCounter = registerSkipCounter(registry, PATH_BACKFILL);
    }

    /**
     * 오늘(KST) 날짜 — 개장일 판정과 당일 가드의 기준. 시계의 zone과 무관하게 KST로 읽는다.
     *
     * @return 오늘(KST)
     */
    public LocalDate todayKst() {
        return LocalDate.ofInstant(clock.instant(), KST);
    }

    /**
     * 조회 직전에 부르는 상한 C(t). 계산 불가면 카운터를 올리고 예외로 막는다.
     *
     * @param path 경로 라벨({@link #PATH_CHAIN}/{@link #PATH_BACKFILL})
     * @param target 로그용 대상(종목 코드 등)
     * @return C(t)
     * @throws ConfirmedTradeDateUnavailableException C(t) 계산 불가
     */
    public LocalDate requireCeiling(String path, String target) {
        return marketOpenGate.confirmedTradeDate().orElseThrow(() -> unavailable(path, target));
    }

    /**
     * 실행 단위 건너뜀을 센다 — 일일 체인이 시작 시점에 C(t)를 계산하지 못했거나 캐치업이 캘린더 로드를 기다리다 시간을 넘긴 경우.
     *
     * @param path 경로 라벨({@link #PATH_BACKFILL}이 아니면 {@link #PATH_CHAIN}으로 센다)
     */
    public void recordUnavailableSkip(String path) {
        (PATH_BACKFILL.equals(path) ? backfillSkipCounter : chainSkipCounter).increment();
    }

    /**
     * 조회 시점 상한과 쓰기 시점 C(t), 오늘(KST)로 행을 거른다. 버린 행은 건수·종목·거래일을 로그에 남긴다.
     *
     * @param rows 검증을 통과한 행
     * @param tradeDateOf 행의 거래일 추출 함수
     * @param fetchCeiling 조회 직전에 {@link #requireCeiling}으로 얻은 상한
     * @param path 경로 라벨
     * @param symbol 종목 코드
     * @param <T> 행 타입
     * @return 저장해도 되는 행(버린 행이 없으면 입력 목록 그대로)
     * @throws ConfirmedTradeDateUnavailableException 쓰기 시점 C(t) 계산 불가
     */
    public <T> List<T> retainConfirmed(
            List<T> rows,
            Function<T, LocalDate> tradeDateOf,
            LocalDate fetchCeiling,
            String path,
            String symbol) {
        LocalDate writeCeiling = requireCeiling(path, symbol);
        LocalDate ceiling = fetchCeiling.isBefore(writeCeiling) ? fetchCeiling : writeCeiling;
        return retain(rows, tradeDateOf, ceiling, path, symbol);
    }

    /**
     * 쓰기 시점 C(t)와 오늘(KST)만으로 행을 거른다 — 조회 단계에서 이미 조회 시점 상한으로 거른 행을 쓰기 직전에 다시 거를 때 쓴다.
     *
     * @param rows 저장할 행
     * @param tradeDateOf 행의 거래일 추출 함수
     * @param path 경로 라벨
     * @param symbol 종목 코드
     * @param <T> 행 타입
     * @return 저장해도 되는 행
     * @throws ConfirmedTradeDateUnavailableException 쓰기 시점 C(t) 계산 불가
     */
    public <T> List<T> retainConfirmed(
            List<T> rows, Function<T, LocalDate> tradeDateOf, String path, String symbol) {
        return retain(rows, tradeDateOf, requireCeiling(path, symbol), path, symbol);
    }

    private <T> List<T> retain(
            List<T> rows,
            Function<T, LocalDate> tradeDateOf,
            LocalDate ceiling,
            String path,
            String symbol) {
        LocalDate today = todayKst();
        List<T> kept = new ArrayList<>(rows.size());
        List<LocalDate> discarded = new ArrayList<>();
        for (T row : rows) {
            LocalDate tradeDate = tradeDateOf.apply(row);
            if (tradeDate.isBefore(today) && !tradeDate.isAfter(ceiling)) {
                kept.add(row);
            } else {
                discarded.add(tradeDate);
            }
        }
        if (discarded.isEmpty()) {
            return rows;
        }
        log.warn(
                "[confirmed-guard] 미확정 행 폐기 — path={}, symbol={}, discarded={}, tradeDates={},"
                        + " ceiling={}, today={}",
                path,
                symbol,
                discarded.size(),
                discarded,
                ceiling,
                today);
        return kept;
    }

    private ConfirmedTradeDateUnavailableException unavailable(String path, String target) {
        recordUnavailableSkip(path);
        log.warn("[confirmed-guard] C(t) 계산 불가 — 국내 쓰기 건너뜀. path={}, target={}", path, target);
        return new ConfirmedTradeDateUnavailableException(
                "C(t) 계산 불가 — 국내 쓰기 건너뜀(path=" + path + ", target=" + target + ")");
    }

    private static Counter registerSkipCounter(MeterRegistry registry, String path) {
        return Counter.builder(SKIP_COUNTER_NAME)
                .description(
                        "국내 확정 거래일 상한 C(t) 계산 불가로 국내 일봉·수급 쓰기를 건너뛴 횟수"
                                + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-006)")
                .tag(PATH_TAG, path)
                .register(registry);
    }
}
