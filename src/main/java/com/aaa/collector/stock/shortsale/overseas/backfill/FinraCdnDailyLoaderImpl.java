package com.aaa.collector.stock.shortsale.overseas.backfill;

import com.aaa.collector.observability.BatchMetrics;
import com.aaa.collector.stock.ShortSaleOverseasRepository;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.shortsale.overseas.FinraSymbolNormalizer;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 하루치 FINRA CDN 파일 본문을 종목별로 합산·매칭·UPSERT하는 기본 구현체 (REQ-BACKFILL-104/-117/-118/-119).
 *
 * <p>{@link FinraCdnShortSaleBackfillOrchestrator}의 {@code loadDate}에서 추출했다(코드리뷰 — PMD
 * CouplingBetweenObjects 완화, 억제 주석 대신 구조 추출). 파싱·심볼 매칭·UPSERT 책임을 이 클래스로 좁혀, 오케스트레이터는 {@link
 * FinraCdnDailyLoader} 인터페이스 1개 타입만 참조한다.
 *
 * <p>{@code kept}/{@code raw}는 TASK-005a 실측 결론에 따른 신호다(SPEC-COLLECTOR-BACKFILL-011 §2.6) — {@code
 * kept}는 저장 시도가 예외 없이 완료된 매칭 심볼 수({@code upsertDaily}가 {@code INSERT ... ON DUPLICATE KEY UPDATE}라
 * 호출 성공=저장 확정, 중복 삽입 시도 포함이라는 kept 정의와 부합), {@code raw}는 병합 이전 파일별 파싱 성공 행수 합("API 원본 응답 행수"는 병합·매칭
 * 이전 시점을 가리킨다는 코디네이터 확정 정의).
 *
 * <p>상장일 게이트(SPEC-COLLECTOR-SHORTSALE-OVERSEAS-002 REQ-SSOG-013~018): 매칭된 종목의 거래일이 {@code
 * listedDate}보다 이르면(당일·이후는 정상 적재) 티커 재사용으로 유입된 타 법인 데이터로 간주해 적재에서 제외한다. {@code listedDate}가
 * 미상({@code null})이면 게이트를 적용하지 않고 무게이트 매칭임을 관측용으로 로깅한다. 이 클래스는 {@link FinraCdnCoveredGapFiller}(정방향
 * covered-gap walk)와 과거 방향 walk 양쪽에서 {@link FinraCdnDailyLoader} 인터페이스를 통해 공유되는 단일 지점이므로, 별도 배선 없이
 * 게이트가 두 경로 모두에 동일하게 관통된다(AC-17).
 *
 * <p>제외 집계 분리(SPEC-COLLECTOR-SHORTSALE-OVERSEAS-004): 제외된 행은 종목이 운영자 판정 완료 상태({@link
 * Stock#isTickerReuseReviewed()})이면 판정 완료 전용 카운터에, 아니면 알림 대상인 기존 티커 재사용 스킵 카운터에 집계한다. 적재 제외 여부와 제외
 * 로그는 판정 상태와 무관하게 종전과 같다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FinraCdnDailyLoaderImpl implements FinraCdnDailyLoader {

    private final FinraCdnFileParser parser;
    private final ShortSaleOverseasRepository shortSaleOverseasRepository;
    private final BatchMetrics batchMetrics;

    @Override
    @SuppressWarnings("PMD.UseConcurrentHashMap") // 단일 스레드 빌드 전용, 이후 읽기만 함
    public FinraCdnDailyLoadOutcome loadDate(
            LocalDate date, List<String> fileBodies, Map<String, Stock> symbolMap) {
        // REQ-SSD-007: 시설/행 합산을 소수 산술로 수행해 정밀도 보존(Long::sum → BigDecimal::add)
        Map<String, BigDecimal> shortSums = new HashMap<>();
        Map<String, BigDecimal> totalSums = new HashMap<>();
        int skipped = 0;
        int raw = 0;
        for (String body : fileBodies) {
            ParsedFileResult parsed = parser.parse(body);
            skipped += parsed.skippedCount();
            raw += parsed.rows().size(); // TASK-005a 후보 A — 병합 전 파일별 파싱 성공 행수 합
            for (ParsedRow row : parsed.rows()) {
                String normalized = FinraSymbolNormalizer.normalize(row.symbol());
                shortSums.merge(normalized, row.shortVolume(), BigDecimal::add);
                totalSums.merge(normalized, row.totalVolume(), BigDecimal::add);
            }
        }

        int unmatched = 0;
        int kept = 0;
        int reviewedExcluded = 0;
        int unreviewedExcluded = 0;
        LocalDateTime now = LocalDateTime.now();
        for (Map.Entry<String, BigDecimal> entry : shortSums.entrySet()) {
            String symbol = entry.getKey();
            Stock stock = symbolMap.get(symbol);
            if (stock == null) {
                unmatched++;
                continue;
            }
            if (isGatedOut(date, symbol, stock)) {
                // 적재 제외는 판정 여부와 무관하다 — 판정 상태는 어느 카운터에 셀지만 정한다(SPEC-COLLECTOR-SHORTSALE-OVERSEAS-004
                // REQ-SSOR-005~007). 판정 완료 종목의 제외는 알림 대상이 아닌 전용 카운터로 분리한다.
                if (stock.isTickerReuseReviewed()) {
                    reviewedExcluded++;
                } else {
                    unreviewedExcluded++;
                }
                continue;
            }
            shortSaleOverseasRepository.upsertDaily(
                    stock.getId(), date, entry.getValue(), totalSums.get(symbol), now, null, null);
            kept++; // ON DUPLICATE KEY UPDATE 호출이 예외 없이 완료 = 저장 확정(§2.6 kept, 중복 삽입 시도 포함)
        }
        // 두 카운터 모두 조건 없이 기록한다(0이어도 호출 — 0 시계열 보장, REQ-SSOR-009/012).
        batchMetrics.recordTickerReuseSkips(unreviewedExcluded);
        batchMetrics.recordTickerReuseReviewedSkips(reviewedExcluded);
        int gateExcluded = reviewedExcluded + unreviewedExcluded; // REQ-SSOR-008 — 합계 의미 유지
        return new FinraCdnDailyLoadOutcome(kept, raw, skipped, unmatched, gateExcluded);
    }

    /**
     * 상장일 게이트를 판정한다 (REQ-SSOG-013/014). {@code listedDate}가 미상이면 게이트를 적용하지 않고 무게이트 매칭임을 관측용으로 로깅한다.
     * 거래일이 상장일보다 이르면(당일·이후는 통과) 티커 재사용 오염 행으로 판단해 제외 대상으로 판정한다.
     *
     * @return 이 행을 적재에서 제외해야 하면 {@code true}
     */
    private boolean isGatedOut(LocalDate date, String symbol, Stock stock) {
        LocalDate listedDate = stock.getListedDate();
        if (listedDate == null) {
            if (log.isDebugEnabled()) {
                log.debug(
                        "상장일 미상 — 게이트 미적용. symbol={}, date={}, stockId={}",
                        symbol,
                        date,
                        stock.getId());
            }
            return false;
        }
        if (date.isBefore(listedDate)) {
            if (log.isInfoEnabled()) {
                log.info(
                        "상장일 게이트 제외 — symbol={}, date={}, listedDate={}, stockId={}",
                        symbol,
                        date,
                        listedDate,
                        stock.getId());
            }
            return true;
        }
        return false;
    }
}
