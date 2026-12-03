package com.aaa.collector.stock;

import com.aaa.collector.backfill.BackfillMetrics;
import com.aaa.collector.backfill.BackfillWindowResult;
import com.aaa.collector.kis.gate.GuardedKisExecutor;
import com.aaa.collector.kis.gate.KeyLeaseRegistry;
import com.aaa.collector.kis.gate.KeyLeaseRegistry.LeaseSession;
import com.aaa.collector.stock.enums.EventType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 예탁원정보 액면교체일정 수집 서비스 (TR HHKDB669105C0, REQ-BATCH5-010~073).
 *
 * <p>단일 호출, {@code SHT_CD=공백}(전체 종목), {@code MARKET_GB=0}(전체), 단일 페이지(PROBE-1: CTS 연속조회 구조적 불가 확정 —
 * top-level cts 필드 없음, 동일 범위 재호출 시 동일 100건). 호출은 단일 보호 게이트 {@link GuardedKisExecutor}를
 * 경유한다(SPEC-COLLECTOR-KISGATE-001 REQ-KISGATE-001) — 기존 3-arg 맨몸 호출(throttle❌·재시도❌·isa 단일키)에서
 * throttle✅·재시도✅·멀티키 lease✅로 바뀐 의도된 동작 변경(패턴 A). 단일 페이지 = 1 batch이므로 자체 {@link LeaseSession}을 1회
 * 연다(REQ-KISGATE-006a). 소진 시 게이트가 예외를 전파한다(패턴 A 종단 = 예외 전파, REQ-KISGATE-022).
 *
 * <p>관심종목만 저장(REQ-BATCH5-050): {@code sht_cd}가 활성 관심종목에 없는 행은 건별 skip + 집계 카운트 로깅(개별 WARN 남발 금지).
 *
 * <p>skip 우선 + 분할/병합 분류(REQ-BATCH5-021/022, CR-01):
 *
 * <ol>
 *   <li>먼저 degenerate/무변동 skip 판정: {@code af<=0 OR bf<=0 OR af==bf} → {@code skippedValidation}
 *   <li>통과분만 {@code af<bf} → "분할", {@code af>bf} → "병합"으로 분류
 * </ol>
 *
 * <p>{@code stream:daily:complete} 미발행(REQ-BATCH5-012). 백필 미수행(REQ-BATCH5-013).
 *
 * <p>{@link DividendScheduleCollectionService} 패턴 답습.
 */
// @MX:ANCHOR: [AUTO] RevSplitCollectionService.collect — 액면교체 수집 진입점
// @MX:REASON: 스케줄러(MarketBatchScheduler.collectRevSplit)에서 직접 호출, fan_in >= 3 예상
// @MX:SPEC: SPEC-COLLECTOR-BATCH-005
@Slf4j
@Service
@RequiredArgsConstructor
public class RevSplitCollectionService {

    /** PROBE-1: KIS TR HHKDB669105C0 응답 최대 행 수 — 100건 초과 불가(구조적 제한). */
    private static final int MAX_ROWS_PER_PAGE = 100;

    /** DECIMAL(12,4) 최대 정수부 자릿수 (10^8 = 99999999). */
    private static final int MAX_DECIMAL_INTEGER_DIGITS = 8;

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String TR_ID = "HHKDB669105C0";
    private static final String PATH = "/uapi/domestic-stock/v1/ksdinfo/rev-split";

    private final GuardedKisExecutor guardedKisExecutor;
    private final KeyLeaseRegistry keyLeaseRegistry;
    private final StockRepository stockRepository;
    private final CorporateEventRepository corporateEventRepository;
    private final CorporateEventInserter corporateEventInserter;

    /**
     * 국내 액면교체 백필 100행 캡 포화 안전밸브 카운터 (SPEC-COLLECTOR-BACKFILL-GROUPC-001 REQ-GC-013). 6번째 생성자 필드로 주입
     * — 카운터 증가는 여기서만(fetchWindowForBackfill throw 직전), 오케스트레이터/{@code isRetryable}은 무오염(카운트 1회
     * 결정성).
     */
    private final BackfillMetrics backfillMetrics;

    /**
     * 액면교체 일정 수집을 실행하고 집계 결과를 반환한다.
     *
     * <p>미래 윈도우 파라미터화: 스케줄러는 today-14/today+60을 전달하고, 향후 백필 마일스톤에서는 청크 범위를 전달할 수
     * 있다(REQ-BATCH5-013).
     *
     * @param from 조회 시작일 (F_DT)
     * @param to 조회 종료일 (T_DT)
     * @return attempted/succeeded/skippedNonWatchlist/skippedValidation 행 수 집계
     */
    public RevSplitCollectionResult collect(LocalDate from, LocalDate to) {
        // 관심종목 맵 — 심볼 기준 조회 (비관심종목 skip 판단용)
        Map<String, Stock> watchlistMap = buildWatchlistMap();

        // REQ-KISGATE-006a: 단일 페이지 = 1 batch — per-batch 헬스 스냅샷 1회 고정
        LeaseSession session = keyLeaseRegistry.openSession();

        // REQ-BATCH5-011: SHT_CD=공백(전체), MARKET_GB=0(전체), F_DT/T_DT 윈도우
        String fromDate = from.format(DATE_FMT);
        String toDate = to.format(DATE_FMT);
        KisRevSplitResponse response = fetch(session, fromDate, toDate);

        List<KisRevSplitResponse.RevSplitRow> rows = response.output1();

        // REQ-BATCH5-073: 빈 output1 → 0건 정상 종료
        if (rows.isEmpty()) {
            log.info("[rev-split] output1 빈 응답 — 단일 페이지 종료");
            return new RevSplitCollectionResult(0, 0, 0, 0);
        }

        // PROBE-1: 100건 캡 도달 시 WARN (윈도우 축소 필요)
        if (rows.size() >= MAX_ROWS_PER_PAGE) {
            log.warn(
                    "[rev-split] {}건 캡 도달 (records={}) — 윈도우 F_DT/T_DT 축소 필요 (PROBE-1)",
                    MAX_ROWS_PER_PAGE,
                    rows.size());
        }

        RowCounts counts = processRows(rows, watchlistMap);
        if (counts.skippedNonWatchlist() > 0) {
            log.info("[rev-split] 비관심종목 skip 집계 — {} 건", counts.skippedNonWatchlist());
        }

        RevSplitCollectionResult result =
                new RevSplitCollectionResult(
                        counts.attempted(),
                        counts.succeeded(),
                        counts.skippedNonWatchlist(),
                        counts.skippedValidation());
        log.info(
                "[rev-split] 수집 완료 — attempted={}, succeeded={}, skippedNonWatchlist={}, skippedValidation={}",
                result.attempted(),
                result.succeeded(),
                result.skippedNonWatchlist(),
                result.skippedValidation());
        return result;
    }

    /**
     * 게이트를 경유해 액면교체 단일 페이지 조회를 수행한다(REQ-BATCH5-011).
     *
     * <p>정기 수집은 {@code SHT_CD=공백}(전체 종목)으로 호출한다 — 기존 BATCH-005 동작 불변.
     *
     * <p>인터럽트 수신 시 플래그를 복원한 뒤 {@link IllegalStateException}으로 전파한다(패턴 A 종단 = 예외 전파).
     */
    private KisRevSplitResponse fetch(LeaseSession session, String fromDate, String toDate) {
        return fetch(session, "", fromDate, toDate);
    }

    /**
     * 게이트를 경유해 액면교체 단일 페이지 조회를 수행한다(REQ-BATCH5-011, SPEC-COLLECTOR-BACKFILL-007 REQ-BACKFILL-095).
     *
     * <p>{@code shtCd}를 파라미터화해 정기 수집(전체 종목, 공백)과 백필(종목지정)이 동일 URI 빌드·게이트 경로를 공유한다. {@code
     * MARKET_GB=0}(전체)은 두 경로 공통.
     *
     * <p>인터럽트 수신 시 플래그를 복원한 뒤 {@link IllegalStateException}으로 전파한다(패턴 A 종단 = 예외 전파).
     */
    private KisRevSplitResponse fetch(
            LeaseSession session, String shtCd, String fromDate, String toDate) {
        try {
            return guardedKisExecutor.execute(
                    session,
                    uri ->
                            uri.path(PATH)
                                    .queryParam("SHT_CD", shtCd)
                                    .queryParam("MARKET_GB", "0")
                                    .queryParam("F_DT", fromDate)
                                    .queryParam("T_DT", toDate)
                                    .queryParam("CTS", "")
                                    .build(),
                    TR_ID,
                    KisRevSplitResponse.class);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("rev-split 수집 중 인터럽트", ie);
        }
    }

    /**
     * [SPEC-COLLECTOR-BACKFILL-007 W5] 종목지정 액면교체 백필 fetch 단계 — 비트랜잭션, DB 미접촉.
     *
     * <p>국내 일봉 백필의 {@code fetchWindow}/{@code persistWindow} 분리 패턴(BackfillWindowExecutor 계약)에 맞춘다.
     * {@code SHT_CD=<종목코드>}(공백 금지, REQ-BACKFILL-096)·{@code F_DT=<플로어>}·{@code T_DT=<today>}·{@code
     * MARKET_GB=0}으로 1회 호출(REQ-BACKFILL-095)하고, 정기 수집과 동일한 매핑 규약({@link #mapToEntity})을 재사용해 적재 대상
     * 엔티티를 구성한다 — 매핑 로직 중복 없음(REQ-BACKFILL-097).
     *
     * <p>[HARD] REQ-BACKFILL-099a: 종료 판정 입력 {@code rawRowCount}는 KIS {@code output1} 원본
     * 행수(degenerate skip 전)로 고정하고, 실제 적재 행수(검증 통과분 {@code validRows.size()})와 결정적으로 분리한다.
     *
     * <p>정기 수집({@link #collect})과 달리 관심종목 필터를 적용하지 않는다 — 호출자가 이미 종목을 지정했다.
     *
     * <p>[SPEC-COLLECTOR-BACKFILL-GROUPC-001 REQ-GC-013/014/031] 원본 응답 행수가 100행 캡({@link
     * #MAX_ROWS_PER_PAGE})에 도달하면 정교한 기간분할 재조회(§3 Exclusions)를 시도하지 않고, {@link
     * RevSplitBackfillCapSaturatedException}을 던져 재시도 없이 terminal FAILED로 종단시킨다(안전밸브). 카운터 {@code
     * aaa_collector_backfill_cap_saturated_total}을 throw 직전 1회 증가시킨다.
     *
     * @param stock 백필 대상 종목 (시딩된 corporate_events status의 target)
     * @param session 호출자가 1회 고정한 per-run 헬스 스냅샷 세션
     * @param from 윈도우 하단 조회 시작일 (F_DT, 고정 플로어)
     * @param to 윈도우 상단 조회 종료일 (T_DT, today)
     * @return 적재 대상 엔티티 + 최소 record_date + 원본 응답 행수
     * @throws RevSplitBackfillCapSaturatedException 원본 응답 행수가 100행 캡에 도달한 경우(REQ-GC-013)
     */
    // @MX:NOTE: [AUTO] 종목지정 백필 fetch — 비tx HTTP 단계. BackfillWindowExecutor가 @Transactional
    // persistWindowForBackfill과 교차 빈으로 순차 호출. rawRowCount=원본 행수(REQ-BACKFILL-099a).
    public RevSplitBackfillFetch fetchWindowForBackfill(
            Stock stock, LeaseSession session, LocalDate from, LocalDate to) {
        KisRevSplitResponse response =
                fetch(session, stock.getSymbol(), from.format(DATE_FMT), to.format(DATE_FMT));
        List<KisRevSplitResponse.RevSplitRow> rows = response.output1();

        // REQ-BACKFILL-099a: 종료 판정 입력 = KIS output1 원본 행수 (degenerate skip 전, 결정적)
        int rawRowCount = rows.size();

        // REQ-GC-013/031: 100행 캡 포화 — 페이징 구조적 불가라 전 범위 미확보 의심, terminal FAILED 안전밸브
        if (rawRowCount >= MAX_ROWS_PER_PAGE) {
            backfillMetrics.recordCapSaturated();
            throw new RevSplitBackfillCapSaturatedException(
                    "단일콜 100행 캡 포화 — 페이징 구조적 불가·절단 의심 (symbol="
                            + stock.getSymbol()
                            + ", records="
                            + rawRowCount
                            + ")");
        }

        // 매핑 재사용(REQ-BACKFILL-097): degenerate skip은 mapToEntity가 null 반환으로 수행
        List<CorporateEvent> validRows = new ArrayList<>();
        for (KisRevSplitResponse.RevSplitRow row : rows) {
            CorporateEvent entity = mapToEntity(row, stock);
            if (entity != null) {
                validRows.add(entity);
            }
        }

        LocalDate oldest =
                validRows.stream()
                        .map(CorporateEvent::getEventDate)
                        .min(LocalDate::compareTo)
                        .orElse(null);
        return new RevSplitBackfillFetch(validRows, oldest, rawRowCount);
    }

    /**
     * [SPEC-COLLECTOR-BACKFILL-007 W5] 종목지정 액면교체 백필 persist 단계 — 적재 대상 엔티티를 INSERT IGNORE 적재한다.
     *
     * <p>{@code MANDATORY} 전파 — 활성 트랜잭션 없이 호출 시 {@code IllegalTransactionStateException}이 발생한다.
     * 트랜잭션은 {@code BackfillWindowExecutor.routePersist}가 소유하며 이 메서드는 그 경계 안에서 호출된다 ({@link
     * com.aaa.collector.stock.daily.DomesticDailyOhlcvCollectionService#persistWindow} 동일 패턴).
     * {@link CorporateEventInserter#insertBatch}(Tier-1 INSERT IGNORE, ON DUPLICATE KEY UPDATE 금지,
     * REQ-BACKFILL-098)로 멱등 적재한다.
     *
     * <p>종료 판정 입력 {@link BackfillWindowResult#rawRowCount()}는 {@code rawRowCount}(KIS 원본 응답 행수,
     * degenerate skip 전, REQ-BACKFILL-099a), 저장 행수 {@link BackfillWindowResult#rowCount()}는 적재 대상
     * {@code validRows.size()}로 분리한다(SPEC-COLLECTOR-BACKFILL-006 3-arg API). {@code
     * oldestTradeDate}는 적재 대상 최소 record_date다(REQ-BACKFILL-099).
     *
     * @param fetch {@link #fetchWindowForBackfill}가 반환한 DTO
     * @return 종료 판정 입력 (oldestTradeDate=최소 record_date, rowCount=저장 행수, rawRowCount=원본 응답 행수)
     */
    // @MX:NOTE: [AUTO] 종목지정 백필 persist — BackfillWindowExecutor @Transactional 경계에서 호출.
    // INSERT IGNORE 적재 후 3-arg BackfillWindowResult(rowCount=validRows.size, rawRowCount=원본) 반환.
    // MANDATORY 가드 — tx 없이 호출 시 즉시 실패.
    @Transactional(propagation = Propagation.MANDATORY)
    public BackfillWindowResult persistWindowForBackfill(RevSplitBackfillFetch fetch) {
        corporateEventInserter.insertBatch(fetch.validRows());
        return new BackfillWindowResult(
                fetch.oldestRecordDate(), fetch.validRows().size(), fetch.rawRowCount());
    }

    private RowCounts processRows(
            List<KisRevSplitResponse.RevSplitRow> rows, Map<String, Stock> watchlistMap) {
        int attempted = 0;
        int succeeded = 0;
        int skippedNonWatchlist = 0;
        int skippedValidation = 0;

        // REQ-INSERT-011: 유효 행 누적 후 격리 삽입
        List<CorporateEvent> batch = new ArrayList<>();

        for (KisRevSplitResponse.RevSplitRow row : rows) {
            attempted++;

            // 키 필드 검증
            String shtCd = row.shtCd();
            if (shtCd == null || shtCd.isBlank()) {
                skippedValidation++;
                log.debug("[rev-split] 검증 실패 (shtCd null/blank) — skip");
                continue;
            }

            // REQ-BATCH5-050: 관심종목이 아니면 skip (집계 카운트만, 개별 WARN 금지)
            Stock stock = watchlistMap.get(shtCd.trim());
            if (stock == null) {
                skippedNonWatchlist++;
                continue;
            }

            // REQ-BATCH5-021/022/070: 매핑 (skip 판정 먼저, 통과분만 분류)
            CorporateEvent entity = mapToEntity(row, stock);
            if (entity == null) {
                skippedValidation++;
                continue;
            }

            batch.add(entity);
            succeeded++;
        }

        // REQ-INSERT-011: 격리 삽입 — 독성 행 skip·잔여 행 계속·커넥션 중단 없음
        if (!batch.isEmpty()) {
            AtomicInteger dbFailures = new AtomicInteger();
            corporateEventInserter.insertBatchIsolated(
                    batch,
                    (entity, ex) -> {
                        log.warn(
                                "[rev-split] 행 저장 실패 — skip (stock={}, error={})",
                                entity.getStock().getSymbol(),
                                ex.getMessage());
                        dbFailures.incrementAndGet();
                    });
            int failures = dbFailures.get();
            succeeded -= failures;
            skippedValidation += failures;
        }

        return new RowCounts(attempted, succeeded, skippedNonWatchlist, skippedValidation);
    }

    /** 활성 관심종목을 symbol → Stock 맵으로 구성. */
    @SuppressWarnings("PMD.UseConcurrentHashMap") // 단일 스레드 빌드 전용, 이후 읽기만 함
    private Map<String, Stock> buildWatchlistMap() {
        Map<String, Stock> map = new HashMap<>();
        for (Stock s : stockRepository.findAllActive()) {
            map.put(s.getSymbol(), s);
        }
        return map;
    }

    /**
     * RevSplitRow → CorporateEvent 매핑.
     *
     * <p>처리 순서: (1) 키/날짜 검증 → (2) 면액 파싱+degenerate skip({@link #parseFaceAmounts}) → (3) 분할/병합 분류 →
     * (4) 비율 산출.
     *
     * <p>[HARD] REQ-BATCH5-025: SPLIT 행 {@code stock_rate}는 V12 컬럼 주석상 "주식배당률"이 아니라 분할비율({@code
     * inter_bf_face_amt / inter_af_face_amt})이다. analyzer가 {@code event_type} 분기로 해석한다.
     *
     * @return null 이면 skip
     */
    @SuppressWarnings("PMD.GuardLogStatement") // debug 파라미터 구성 비용은 무시 가능
    private CorporateEvent mapToEntity(KisRevSplitResponse.RevSplitRow row, Stock stock) {
        // record_date 검증 및 파싱
        String recordDate = row.recordDate();
        if (recordDate == null || recordDate.isBlank()) {
            log.debug("[rev-split] 검증 실패 (recordDate null) — sht_cd={}", row.shtCd());
            return null;
        }

        LocalDate eventDate;
        try {
            eventDate = LocalDate.parse(recordDate, DATE_FMT);
        } catch (DateTimeParseException e) {
            log.debug(
                    "[rev-split] 날짜 파싱 실패 (recordDate={}) — sht_cd={}, error={}",
                    recordDate,
                    row.shtCd(),
                    e.getMessage());
            return null;
        }

        // 면액 파싱 + degenerate/무변동 skip (REQ-BATCH5-022, CR-01)
        Optional<long[]> faceAmountsOpt = parseFaceAmounts(row);
        if (faceAmountsOpt.isEmpty()) {
            return null;
        }
        long bf = faceAmountsOpt.get()[0];
        long af = faceAmountsOpt.get()[1];

        // REQ-BATCH5-021: 통과분만 분할(af<bf)/병합(af>bf) 분류
        String eventSubtype = af < bf ? "분할" : "병합";

        // REQ-BATCH5-023: 분할비율 = bf/af (분할>1·병합<1), scale 4·HALF_UP 필수
        // (선례 parseRateOrNull setScale(4,HALF_UP)·DECIMAL(12,4) 정합 — MA-01)
        // [HARD] REQ-BATCH5-025: SPLIT 행 stock_rate = 분할비율(bf/af), 주식배당률 아님
        BigDecimal stockRate = calcSplitRatio(bf, af, row.shtCd());
        if (stockRate == null) {
            return null; // DECIMAL(12,4) 정수부 경계 초과 → skip
        }

        // REQ-BATCH5-020: corporate_events 매핑
        // 미사용
        // 컬럼(pay_date/stock_pay_date/odd_pay_date/cash_amount/cash_rate/stock_kind/high_dividend_flag)은 null
        return CorporateEvent.builder()
                .stock(stock)
                .eventType(EventType.SPLIT)
                .eventDate(eventDate)
                .eventSubtype(eventSubtype)
                .faceValue(af) // inter_af_face_amt (교체 후 면액)
                .stockRate(stockRate) // 분할비율(bf/af) — 주식배당률 아님 (REQ-BATCH5-025)
                .build();
    }

    /**
     * 면액 파싱 및 degenerate/무변동 검증 (CR-01).
     *
     * <p>검증 순서: 파싱 실패 → empty, degenerate({@code af<=0 OR bf<=0}) → empty, 무변동({@code af==bf}) →
     * empty. 통과분만 {@code Optional.of([bf, af])} 반환.
     *
     * @return {@code Optional<long[]>} — empty이면 skip
     */
    @SuppressWarnings("PMD.GuardLogStatement") // debug 파라미터 구성 비용은 무시 가능
    private Optional<long[]> parseFaceAmounts(KisRevSplitResponse.RevSplitRow row) {
        Long bf = parseLongOrNull(row.interBfFaceAmt());
        Long af = parseLongOrNull(row.interAfFaceAmt());
        if (bf == null || af == null) {
            log.debug(
                    "[rev-split] 면액 파싱 실패 — sht_cd={}, bf={}, af={}",
                    row.shtCd(),
                    row.interBfFaceAmt(),
                    row.interAfFaceAmt());
            return Optional.empty();
        }
        // af<=0 OR bf<=0 → 분모 0/음수 비율 산출 불가 (실측 900250 bf=0/af=2, 900070 bf=0/af=1)
        // af==bf → 동일면액 무조정
        if (af <= 0 || bf <= 0 || af.equals(bf)) {
            log.debug(
                    "[rev-split] degenerate/무변동 skip (bf={}, af={}) — sht_cd={}",
                    bf,
                    af,
                    row.shtCd());
            return Optional.empty();
        }
        return Optional.of(new long[] {bf, af});
    }

    /**
     * 분할비율 산출: {@code bf.divide(af, 4, HALF_UP)}.
     *
     * <p>비종료 소수(예 100/300=0.333…) 처리: {@code RoundingMode.HALF_UP} 필수 — 미지정 시 {@code
     * ArithmeticException}(MA-01). 선례 {@code parseRateOrNull} {@code setScale(4, HALF_UP)} 정합.
     *
     * <p>DECIMAL(12,4) 정수부 경계({@code <10^8}) 초과 시 null 반환 → 행 skip(REQ-BATCH5-070).
     *
     * @return null 이면 skip
     */
    private BigDecimal calcSplitRatio(long bf, long af, String shtCd) {
        BigDecimal bfBd = BigDecimal.valueOf(bf);
        BigDecimal afBd = BigDecimal.valueOf(af);
        BigDecimal ratio = bfBd.divide(afBd, 4, RoundingMode.HALF_UP);
        // DECIMAL(12,4) 정수부 경계 검사 (선례 parseRateOrNull 패턴)
        if (ratio.precision() - ratio.scale() > MAX_DECIMAL_INTEGER_DIGITS) {
            log.debug(
                    "[rev-split] 분할비율 경계 초과 — sht_cd={}, bf={}, af={}, ratio={}",
                    shtCd,
                    bf,
                    af,
                    ratio);
            return null;
        }
        return ratio;
    }

    private Long parseLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            BigDecimal bd = new BigDecimal(raw.trim());
            return bd.longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    /** 페이지 행 처리 결과 집계 (내부 전달용). */
    private record RowCounts(
            int attempted, int succeeded, int skippedNonWatchlist, int skippedValidation) {}
}
