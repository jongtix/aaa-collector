package com.aaa.collector.stock.supply;

import com.aaa.collector.backfill.BackfillStatus;
import com.aaa.collector.backfill.BackfillWindowResult;
import com.aaa.collector.common.gate.ConfirmedTradeDateUnavailableException;
import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.kis.KisRateLimitException;
import com.aaa.collector.kis.gate.GuardedKisExecutor;
import com.aaa.collector.kis.gate.KeyLeaseRegistry;
import com.aaa.collector.kis.gate.KeyLeaseRegistry.LeaseSession;
import com.aaa.collector.kis.gate.NoHealthyKeyException;
import com.aaa.collector.kis.token.KisTokenIssueException;
import com.aaa.collector.stock.ShortSaleDomestic;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.StockRepository;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriBuilder;

/**
 * 종목별 공매도 일별추이 수집 서비스 (TR FHPST04830000).
 *
 * <p>{@link InvestorTrendCollectionService}와 동일 골격. {@code FID_INPUT_DATE_1}(시작=today−14일)/{@code
 * FID_INPUT_DATE_2}(종료=today) 기간 조회로 14일 윈도우를 1회 호출에 충족한다(REQ-BATCH2-040).
 *
 * <p>매핑(REQ-BATCH2-041): 공매도 체결/거래대금 + 비율 + 누적. 금액은 원 단위 무변환(REQ-BATCH2-042 / OI-2).
 *
 * <p>검증(REQ-BATCH2-060~063): 비율 절댓값 ≥ 1000(DECIMAL(7,4) 경계) 초과·음수 수량/금액·null·파싱 실패 건별 skip. 14일 윈도우
 * 밖 행 제외. 빈 응답은 0건 succeeded.
 *
 * <p>침묵 드롭(REQ-OBSV-023): 검증 통과 행들을 {@link ShortSaleInserter}로 종목별 배치 삽입한다 — 인서터가 JDBC 경고 체인에서 비-중복
 * 드롭을 캡처하고 {@link com.aaa.collector.observability.BatchMetrics}에 기록한다. 본 서비스는 도메인 검증·매핑·skip 집계만
 * 담당한다.
 *
 * <p>저장 가드(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-005): 일일·백필 모든 쓰기 지점에서 {@link
 * DomesticConfirmedWriteGuard}로 당일 행과 확정 거래일 상한 C(t)보다 늦은 행을 버린다. 정정 배치의 단일 날짜 재조회 진입점({@link
 * #fetchSingleDate}, {@link #fetchLegacyBackfillWindow})은 새 행을 쓰지 않으므로 가드 대상이 아니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
// @MX:ANCHOR: [AUTO] 공매도 일별추이 수집 진입점 — 게이트 경유 키 lease·매핑·비율 경계 검증·멱등 저장·skip 집계 담당
// @MX:REASON: SPEC-COLLECTOR-BATCH-002 REQ-BATCH2-010~012,-040~042,-060~063,
// SPEC-COLLECTOR-KISGATE-001 REQ-KISGATE-001,-020,-024 — 게이트 경유 통합 진입점
// @MX:SPEC: SPEC-COLLECTOR-BATCH-002, SPEC-COLLECTOR-KISGATE-001
public class ShortSaleCollectionService {

    static final int LOOKBACK_CALENDAR_DAYS = 14;

    /**
     * 백필 수집 윈도우 캘린더 일수 — API 범위 파라미터 지원, 단일 호출 최대 61행(≈90달력일)을 전부 포착.
     *
     * <p>{@code public} — {@link com.aaa.collector.stock.backfill.StockRangeCoveredGapFiller}(정방향 갭
     * walk 스텝 폭)가 직접 참조한다(SPEC-COLLECTOR-BACKFILL-011). 이 상수가 바뀌면 스텝 폭도 자동으로 함께 바뀐다 — 리터럴 중복 금지.
     */
    public static final int BACKFILL_LOOKBACK_CALENDAR_DAYS = 90;

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final String TR_ID = "FHPST04830000";
    private static final String PATH = "/uapi/domestic-stock/v1/quotations/daily-short-sale";

    private final StockRepository stockRepository;
    private final ShortSaleRowMapper mapper;
    private final ShortSaleInserter inserter;
    private final GuardedKisExecutor guardedKisExecutor;
    private final KeyLeaseRegistry keyLeaseRegistry;

    /** 당일·미확정 행 저장 가드 (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-005). */
    private final DomesticConfirmedWriteGuard confirmedWriteGuard;

    /**
     * 공매도 일별추이 수집을 실행하고 집계 결과를 반환한다 (활성종목 자체 조회).
     *
     * @param today 수집 기준일
     * @return 시도/성공/skip 종목 수 집계
     */
    public SupplyDemandResult collect(LocalDate today) {
        return collect(today, stockRepository.findAllActiveTradable());
    }

    /**
     * 공매도 일별추이 수집을 실행하고 집계 결과를 반환한다 (활성종목 외부 주입 — 통합 진입점이 1회 조회를 공유).
     *
     * <p>조회 기간은 {@code [tradeDate − 14일, tradeDate]}다. 일일 체인은 확정 거래일 상한 C(t)를 넘긴다
     * (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-003).
     *
     * @param tradeDate 조회 종료일(대상 거래일)
     * @param activeStocks 활성 관심종목 목록
     * @return 시도/성공/skip 종목 수 집계
     */
    public SupplyDemandResult collect(LocalDate tradeDate, List<Stock> activeStocks) {
        if (activeStocks.isEmpty()) {
            log.info("[short-sale] 수집 대상 없음 — activeStocks=0");
            return new SupplyDemandResult(0, 0, 0);
        }

        // REQ-KISGATE-006a: per-batch 헬스 스냅샷 1회 고정
        LeaseSession session = keyLeaseRegistry.openSession();
        int total = activeStocks.size();

        // REQ-KISGATE-024, REQ-KEYDIST-020 보존: 빈 스냅샷 = 전 키 사망 → skip-all + ERROR + no fallback
        if (session.isEmpty()) {
            log.error(
                    "[short-sale] 모든 키 죽음 — per-stock 수집 0회, 전체 skip. attempted={}, succeeded=0, skipped={}",
                    total,
                    total);
            return new SupplyDemandResult(total, 0, total);
        }

        LocalDate windowStart = tradeDate.minusDays(LOOKBACK_CALENDAR_DAYS);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();

        // 키 선택은 게이트가 세션 스냅샷에서 동적 lease한다(REQ-KISGATE-020). 모든 종목이 동일 세션 공유(REQ-KISGATE-031).
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Stock stock : activeStocks) {
                executor.submit(
                        () ->
                                collectStock(
                                        stock,
                                        session,
                                        tradeDate,
                                        windowStart,
                                        succeeded,
                                        skipped));
            }
        }

        SupplyDemandResult result = new SupplyDemandResult(total, succeeded.get(), skipped.get());
        log.info(
                "[short-sale] 수집 완료 — attempted={}, succeeded={}, skipped={}",
                result.attempted(),
                result.succeeded(),
                result.skipped());
        return result;
    }

    private void collectStock(
            Stock stock,
            LeaseSession session,
            LocalDate tradeDate,
            LocalDate windowStart,
            AtomicInteger succeeded,
            AtomicInteger skipped) {

        String symbol = stock.getSymbol();
        try {
            LocalDate fetchCeiling =
                    confirmedWriteGuard.requireCeiling(
                            DomesticConfirmedWriteGuard.PATH_CHAIN, symbol);
            KisShortSaleResponse response = fetch(session, symbol, windowStart, tradeDate);
            saveValidRows(
                    stock,
                    symbol,
                    response,
                    new WriteScope(
                            tradeDate,
                            windowStart,
                            fetchCeiling,
                            DomesticConfirmedWriteGuard.PATH_CHAIN));
            succeeded.incrementAndGet();

        } catch (ConfirmedTradeDateUnavailableException e) {
            // REQ-AM2-006: C(t) 계산 불가 — 이 종목은 쓰지 않는다(가드가 카운터·로그를 남겼다)
            skipped.incrementAndGet();

        } catch (KisRateLimitException | RestClientException e) {
            // REQ-KISGATE-022: retryable 재시도 소진 → graceful skip
            log.warn("[short-sale] skip (재시도 소진) — symbol={}, reason={}", symbol, e.getMessage());
            skipped.incrementAndGet();
        } catch (InterruptedException e) {
            // RETRY-001 REQ-RETRY-017 보존: 인터럽트 플래그 복원 후 skip
            Thread.currentThread().interrupt();
            log.warn("[short-sale] 인터럽트 — symbol={} skip", symbol);
            skipped.incrementAndGet();
        } catch (NoHealthyKeyException e) {
            log.warn("[short-sale] 건강 키 0개로 skip — symbol={}", symbol);
            skipped.incrementAndGet();
        } catch (KisTokenIssueException e) {
            log.warn("[short-sale] 토큰 발급 실패로 skip — symbol={}, error={}", symbol, e.getMessage());
            skipped.incrementAndGet();
        }
    }

    /**
     * 백필용 윈도우 1구간 수집 — 당일 수집과 동일한 매핑·검증·INSERT IGNORE 경로를 재사용한다 (REQ-BACKFILL-002).
     *
     * <p>당일 경로({@link #collect(LocalDate)})와 차이는 두 가지뿐이다: (1) {@code (from, to)} 기간을 호출자가 직접 지정해 과거
     * 윈도우를 요청할 수 있고, (2) 종료 판정 입력인 {@link BackfillWindowResult}를 반환한다. {@link ShortSaleRowMapper}의
     * 윈도우 필터·검증·매핑을 그대로 거치므로 새 파싱 분기를 만들지 않는다.
     *
     * <p>[CR-02] 공매도는 fetch가 기간 윈도우(그룹 A식)이나 종료 판정은 그룹 B(0건/연속 무전진)다 — 종료는 T5/T6 책임이며 본 메서드는 최소
     * 거래일·행 수만 노출한다. 예외는 호출자(T6)가 상태 전이로 처리하도록 전파한다.
     *
     * @param stock 백필 대상 종목 (활성, REQ-BACKFILL-006)
     * @param session 호출자가 1회 고정한 per-run 헬스 스냅샷 세션
     * @param from 윈도우 하단 조회 시작일 ({@code FID_INPUT_DATE_1})
     * @param to 윈도우 상단 조회 종료일 ({@code FID_INPUT_DATE_2}, anchor)
     * @return 적재 대상 행의 최소 거래일 + 행 수 (적재 대상 없으면 {@link BackfillWindowResult#EMPTY})
     * @throws InterruptedException 게이트 호출 인터럽트 시 전파
     */
    public BackfillWindowResult collectWindow(
            Stock stock, LeaseSession session, LocalDate from, LocalDate to)
            throws InterruptedException {
        String symbol = stock.getSymbol();
        LocalDate fetchCeiling =
                confirmedWriteGuard.requireCeiling(
                        DomesticConfirmedWriteGuard.PATH_BACKFILL, symbol);
        KisShortSaleResponse response = fetch(session, symbol, from, to);
        List<ShortSaleDomestic> validEntities =
                saveValidRows(
                        stock,
                        symbol,
                        response,
                        new WriteScope(
                                to, from, fetchCeiling, DomesticConfirmedWriteGuard.PATH_BACKFILL));
        if (validEntities.isEmpty()) {
            return BackfillWindowResult.EMPTY;
        }
        // 매퍼가 이미 LocalDate로 파싱한 거래일에서 최소값을 직접 도출한다 — 2차 재파싱 없음.
        LocalDate oldest =
                validEntities.stream()
                        .map(ShortSaleDomestic::getTradeDate)
                        .min(Comparator.naturalOrder())
                        .orElseThrow();
        return new BackfillWindowResult(oldest, validEntities.size());
    }

    /**
     * 단일 날짜 TR04 재조회 — {@code acml_vol} 채움 3분기 판정
     * 가드(SPEC-COLLECTOR-SHORTSALE-VOLRATE-CORRECTION-001 M3/M4)와 레거시 백필 루프(M6)가 재사용하는 좁은 스코프 진입점이다.
     *
     * <p>내부적으로 {@link #fetch(LeaseSession, String, LocalDate, LocalDate)}를 {@code from == to ==
     * date}로 호출한다 — 기존 기간 조회 경로를 그대로 재사용할 뿐 신규 HTTP 경로를 추가하지 않는다(plan.md §M3 "TR04 재조회 클라이언트 배선").
     *
     * @param session 호출자가 고정한 per-run 헬스 스냅샷 세션
     * @param symbol 종목 코드
     * @param date 재조회 대상 단일 거래일
     * @return TR04 응답(해당 날짜의 행이 없으면 {@code output2}가 빈 목록일 수 있음)
     * @throws InterruptedException 게이트 호출 인터럽트 시 전파
     */
    public KisShortSaleResponse fetchSingleDate(LeaseSession session, String symbol, LocalDate date)
            throws InterruptedException {
        return fetch(session, symbol, date, date);
    }

    /**
     * 종목×기간 윈도우 TR04 재조회 — 레거시 {@code acml_vol} 백필
     * 루프(SPEC-COLLECTOR-SHORTSALE-VOLRATE-CORRECTION-001 M6)가 재사용하는 좁은 스코프 진입점이다.
     *
     * <p>{@link #fetchSingleDate}와 동일한 패턴으로 {@link #fetch(LeaseSession, String, LocalDate,
     * LocalDate)}를 그대로 재사용한다 — 신규 HTTP 경로나 rate-limiting 로직을 추가하지 않는다(REQ-SSVC-070). 임의의 {@code
     * (from, to)} 기간을 받아 {@link #BACKFILL_LOOKBACK_CALENDAR_DAYS}(90일) 이하 윈도우당 1회 호출로 여러 날짜의 응답을 한
     * 번에 반환받아, 종목당 다건의 결측 거래일을 개별 단일-날짜 호출 대신 윈도우 단위로 묶어 TR04 호출 횟수를 줄인다(plan.md §M6 "TR04 기간 조회,
     * 90일 윈도우당 ~60행 반환").
     *
     * @param session 호출자가 고정한 per-run 헬스 스냅샷 세션
     * @param symbol 종목 코드
     * @param from 조회 시작일 ({@code FID_INPUT_DATE_1})
     * @param to 조회 종료일 ({@code FID_INPUT_DATE_2})
     * @return TR04 응답(구간 내 값이 없으면 {@code output2}가 빈 목록일 수 있음)
     * @throws InterruptedException 게이트 호출 인터럽트 시 전파
     */
    public KisShortSaleResponse fetchLegacyBackfillWindow(
            LeaseSession session, String symbol, LocalDate from, LocalDate to)
            throws InterruptedException {
        return fetch(session, symbol, from, to);
    }

    private KisShortSaleResponse fetch(
            LeaseSession session, String symbol, LocalDate from, LocalDate to)
            throws InterruptedException {
        String fromDate = from.format(DATE_FMT);
        String toDate = to.format(DATE_FMT);
        Function<UriBuilder, URI> uriCustomizer =
                uri ->
                        uri.path(PATH)
                                .queryParam("FID_COND_MRKT_DIV_CODE", "J")
                                .queryParam("FID_INPUT_ISCD", symbol)
                                .queryParam("FID_INPUT_DATE_1", fromDate)
                                .queryParam("FID_INPUT_DATE_2", toDate)
                                .build();
        return guardedKisExecutor.execute(
                session, uriCustomizer, TR_ID, KisShortSaleResponse.class);
    }

    /**
     * [T4] fetch 단계 — HTTP 호출·매핑·검증·윈도우 필터를 수행하고 INSERT하지 않는다.
     *
     * <p>{@code status.lastCollectedDate}를 anchor(= FID_INPUT_DATE_2)로, anchor − 14 달력일을
     * FID_INPUT_DATE_1로 삼아 KIS API를 호출한다. 공매도는 그룹 B 소속이나 fetch 자체는 기간 윈도우 방식이다(CR-02). 검증 통과 엔티티와
     * 최소 거래일을 {@link ShortSaleFetch}로 반환한다. DB 접촉 없음.
     *
     * <p>[HARD] silent-drop 계측({@code SilentDropWarningCounter}, {@code
     * batchMetrics.recordSilentDrops})은 {@link #persistWindow}에 잔류한다 — {@link
     * ShortSaleInserter#insertBatch}가 내부에서 처리한다.
     *
     * @param status 현재 백필 상태 (lastCollectedDate = anchor)
     * @param stock 백필 대상 종목
     * @param session 호출자가 고정한 per-run 헬스 스냅샷 세션
     * @return 검증 통과 엔티티 목록 + 최소 거래일 + 행 수 (없으면 rows=빈목록, oldestTradeDate=null, rowCount=0)
     * @throws InterruptedException 게이트 호출 인터럽트 시 전파
     */
    // @MX:NOTE: [AUTO] fetchWindow — 비tx HTTP 단계. DB 미접촉. BackfillWindowExecutor가 @Transactional
    // persistWindow와 교차 빈으로 순차 호출.
    public ShortSaleFetch fetchWindow(BackfillStatus status, Stock stock, LeaseSession session)
            throws InterruptedException {
        LocalDate anchor = status.getLastCollectedDate();
        LocalDate from = anchor.minusDays(BACKFILL_LOOKBACK_CALENDAR_DAYS);
        String symbol = stock.getSymbol();
        LocalDate fetchCeiling =
                confirmedWriteGuard.requireCeiling(
                        DomesticConfirmedWriteGuard.PATH_BACKFILL, symbol);
        KisShortSaleResponse response = fetch(session, symbol, from, anchor);
        // REQ-AM2-005: 조회 시점 상한으로 미확정 행을 fetch DTO에서 뺀다
        List<ShortSaleDomestic> validEntities =
                confirmedWriteGuard.retainConfirmed(
                        mapper.collectValid(stock, symbol, response, anchor, from),
                        ShortSaleDomestic::getTradeDate,
                        fetchCeiling,
                        DomesticConfirmedWriteGuard.PATH_BACKFILL,
                        symbol);
        if (validEntities.isEmpty()) {
            return new ShortSaleFetch(List.of(), null, 0);
        }
        LocalDate oldest =
                validEntities.stream()
                        .map(ShortSaleDomestic::getTradeDate)
                        .min(Comparator.naturalOrder())
                        .orElseThrow();
        return new ShortSaleFetch(validEntities, oldest, validEntities.size());
    }

    /**
     * [T4] persist 단계 — {@link ShortSaleFetch}의 엔티티를 INSERT IGNORE 배치 적재한다.
     *
     * <p>@Transactional 없음 — 트랜잭션은 {@code BackfillWindowExecutor}(T7)가 소유한다(REQ-TXBOUNDARY-002).
     * [HARD] silent-drop 계측은 {@link ShortSaleInserter#insertBatch} 내부에서 처리된다 — persist 경로에 잔류.
     *
     * @param status 백필 상태 (anchor 로깅용)
     * @param stock 백필 대상 종목
     * @param fetch fetchWindow가 반환한 DTO
     * @return 적재 대상 행의 최소 거래일 + 행 수 (fetch가 빈 경우 {@link BackfillWindowResult#EMPTY})
     */
    // @MX:NOTE: [AUTO] persistWindow — BackfillWindowExecutor @Transactional에 MANDATORY 전파로 합류.
    // INSERT + 결과 구성 담당.
    @Transactional(propagation = Propagation.MANDATORY)
    public BackfillWindowResult persistWindow(
            BackfillStatus status, Stock stock, ShortSaleFetch fetch) {
        if (fetch.rows().isEmpty()) {
            if (log.isDebugEnabled()) {
                log.debug(
                        "[short-sale][backfill] persistWindow 스킵 (빈 fetch) — symbol={}, anchor={}",
                        stock.getSymbol(),
                        status.getLastCollectedDate());
            }
            return BackfillWindowResult.EMPTY;
        }
        // REQ-AM2-005: 쓰기 시점 C(t)로 다시 거른다. 계산 불가면 예외로 트랜잭션을 되돌린다(진행점 불변)
        List<ShortSaleDomestic> rows =
                confirmedWriteGuard.retainConfirmed(
                        fetch.rows(),
                        ShortSaleDomestic::getTradeDate,
                        DomesticConfirmedWriteGuard.PATH_BACKFILL,
                        stock.getSymbol());
        if (!rows.isEmpty()) {
            inserter.insertBatch(rows);
        }
        return new BackfillWindowResult(fetch.oldestTradeDate(), fetch.rowCount());
    }

    /**
     * 검증·매핑·윈도우 필터·경계 커버리지 관측은 mapper에 위임하고, 결과 엔티티를 배치 삽입한 뒤 반환한다.
     *
     * <p>당일 경로({@link #collectStock})는 반환값을 무시하고, 백필 경로({@link #collectWindow})는 최소 거래일·행 수 도출에
     * 사용한다 — 동일 매핑·검증·적재 경로를 공유한다(REQ-BACKFILL-002).
     *
     * @param scope 윈도우 상단·하단과 저장 가드 입력(조회 시점 상한·경로)
     * @return 적재한 검증 통과 엔티티 목록 (없으면 빈 목록)
     */
    private List<ShortSaleDomestic> saveValidRows(
            Stock stock, String symbol, KisShortSaleResponse response, WriteScope scope) {
        List<ShortSaleDomestic> validEntities =
                confirmedWriteGuard.retainConfirmed(
                        mapper.collectValid(
                                stock, symbol, response, scope.windowEnd(), scope.windowStart()),
                        ShortSaleDomestic::getTradeDate,
                        scope.fetchCeiling(),
                        scope.path(),
                        symbol);
        if (validEntities.isEmpty()) {
            return validEntities;
        }
        inserter.insertBatch(validEntities);
        return validEntities;
    }

    /**
     * 한 번의 적재에 쓰는 윈도우와 저장 가드 입력 묶음.
     *
     * @param windowEnd 윈도우 상단(조회 종료일)
     * @param windowStart 윈도우 하단
     * @param fetchCeiling 조회 직전에 잡은 상한 C(t)
     * @param path 저장 가드 경로 라벨
     */
    private record WriteScope(
            LocalDate windowEnd, LocalDate windowStart, LocalDate fetchCeiling, String path) {}
}
