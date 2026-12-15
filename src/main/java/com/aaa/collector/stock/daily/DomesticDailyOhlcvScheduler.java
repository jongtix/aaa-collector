package com.aaa.collector.stock.daily;

import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.observability.BatchMetrics;
import com.aaa.collector.schedule.BatchCrons;
import com.aaa.collector.stock.supply.DomesticSupplyDemandCollectionService;
import java.time.LocalDate;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 국내 일봉 OHLCV 수집 스케줄러.
 *
 * <p>평일 07:00 KST({@link BatchCrons#DOMESTIC_DAILY_CHAIN_CRON}, {@code Asia/Seoul}) — 다음 개장일 아침에 직전
 * 개장일 봉을 수집한다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002/003, D-1·D-3). KIS 국내 일봉은 거래일 저녁에 애프터마켓 종가를
 * 보여 주다가 다음 개장일 아침에 정규장 값으로 되돌아오므로(복귀), 그 뒤에 수집한다. 대상일은 오늘이 아니라 확정 거래일 상한 C(t)(오늘 이전의 마지막 개장일)다.
 *
 * <p>실행 판정 순서:
 *
 * <ol>
 *   <li>C(t) 계산 불가(캘린더 미로드·평가 날짜 누락) — 아무것도 쓰지 않고, 완료 스탬프도 찍지 않으며 건너뜀 카운터를 올린다(REQ-AM2-006).
 *   <li>오늘이 휴장일 — KIS 호출 없이 체인 2라벨만 0-집계로 stamp한다(REQ-AM2-004). 일봉 라벨 stamp·완료 이벤트 발행은 하지 않는다 — 새
 *       봉이 없는데 발행하면 analyzer가 같은 거래일을 다시 추론한다.
 *   <li>그 밖 — 대상일 C(t)로 일봉 → 발행 → 수급 2종을 수집한다.
 * </ol>
 *
 * <p>{@code fixedDelay}/{@code fixedRate} 미사용 — Virtual Threads 버그 회피(ADR-008, REQ-BATCH-051).
 *
 * <p>인라인 체인(SPEC-COLLECTOR-BATCH-002 REQ-BATCH2-001~004): 일봉 수집 + {@code stream:daily:complete} 발행
 * 완료 후 체인용 수급 2종(투자자·공매도) 수집({@link DomesticSupplyDemandCollectionService#collectAll})을 인라인 후속 단계로
 * 호출한다. 신용잔고는 독립 트리거로 분리됐다(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002). 일봉 단계와 수급 단계를 분리된 try로 감싸 — 일봉
 * 실패가 수급을 막지 않으며(REQ-BATCH2-002), 수급 예외가 스케줄러 스레드를 종료시키지 않는다(REQ-BATCH2-003).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DomesticDailyOhlcvScheduler {

    /** 국내 일봉 배치 계측 라벨 (REQ-OBSV-020/021). */
    private static final String BATCH_LABEL = "domestic-daily";

    private final DomesticDailyOhlcvCollectionService collectionService;
    private final DailyCompletePublisher publisher;
    private final DomesticSupplyDemandCollectionService supplyDemandService;
    private final BatchMetrics batchMetrics;
    private final MarketOpenGate marketOpenGate;
    private final DomesticConfirmedWriteGuard confirmedWriteGuard;

    /**
     * 국내 일봉 수집 배치 진입점 (REQ-BATCH-050, REQ-BATCH-051) + 체인용 수급 2종 인라인 체인(REQ-BATCH2-001~004).
     *
     * <p>캐치업 재실행(SPEC-COLLECTOR-CATCHUP-001)도 이 진입점을 부르므로 같은 대상일·가드 규칙을 따른다.
     *
     * <p>예외 흡수: 일봉 수집·발행, 수급 수집 각 단계의 예외가 전파되어 스케줄러 스레드가 종료되는 것을 방지한다. 일봉 단계 예외는 수급 단계를 막지 않는다(단계 간
     * 독립). 예외는 ERROR 로그로 남긴다.
     */
    // @MX:NOTE: [AUTO] 국내 일봉 체인 진입점 — cron(07:00)·캐치업 재실행이 같은 대상일 C(t) 판정을 공유한다.
    // 대상일을 벽시계로 정하면 복귀 전 봉이 굳는다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-003/004/006).
    @Scheduled(
            cron = BatchCrons.DOMESTIC_DAILY_CHAIN_CRON,
            zone = BatchCrons.DOMESTIC_DAILY_CHAIN_ZONE)
    public void collectDaily() {
        Optional<LocalDate> confirmed = marketOpenGate.confirmedTradeDate();
        if (confirmed.isEmpty()) {
            // REQ-AM2-006: 계산 불가 실행은 완료 스탬프 없이 건너뛰고 카운터로 드러낸다(기대 시리즈도 absent라 B-1이 못 울린다)
            confirmedWriteGuard.recordUnavailableSkip(DomesticConfirmedWriteGuard.PATH_CHAIN);
            log.warn("[domestic-daily] 확정 거래일 상한 C(t) 계산 불가 — 체인 건너뜀(완료 스탬프 없음)");
            return;
        }
        LocalDate runDay = confirmedWriteGuard.todayKst();
        if (!marketOpenGate.isOpenDay(runDay)) {
            log.info("[domestic-daily] 휴장일 — 체인 수집 없음, 체인 2라벨 0-집계 stamp. runDay={}", runDay);
            supplyDemandService.recordChainNonOpenDaySkip();
            return;
        }
        LocalDate target = confirmed.get();
        log.info("[domestic-daily] 수집 배치 시작 — runDay={}, target={}", runDay, target);
        collectDailyOhlcv(target);
        // REQ-BATCH2-001/002: 일봉 발행 후(또는 일봉 실패 시에도) 체인용 수급 2종 인라인 트리거 — 단계 간 독립
        collectSupplyDemand(target);
    }

    /** 일봉 수집 + 완료 이벤트 발행. 예외는 흡수(REQ-BATCH-051)하여 후속 수급 단계로 진행한다. */
    @SuppressWarnings("PMD.AvoidCatchingGenericException") // 스케줄러 스레드 종료 방지 — 기존 ETF 스케줄러와 동일 패턴
    private void collectDailyOhlcv(LocalDate target) {
        try {
            CollectionResult result = collectionService.collect(target);
            publisher.publish(result, "domestic");
            // REQ-OBSV-020/021: 배치 집계 계측 — fail은 결과에 명시 카운트가 없어 attempted-succeeded-skipped로 유도.
            long fail =
                    Math.max(0L, (long) result.attempted() - result.succeeded() - result.skipped());
            batchMetrics.recordCompletion(
                    BATCH_LABEL, result.attempted(), result.succeeded(), fail, result.skipped());
            log.info(
                    "[domestic-daily] 수집 배치 완료 — attempted={}, succeeded={}, skipped={}",
                    result.attempted(),
                    result.succeeded(),
                    result.skipped());
        } catch (Exception e) {
            log.error("[domestic-daily] 수집 배치 예외 — 다음 실행 때 재시도", e);
        }
    }

    /** 체인용 수급 2종 인라인 수집. 예외를 체인 내부에서 격리하여 스케줄러 스레드 종료를 방지한다(REQ-BATCH2-003). */
    @SuppressWarnings("PMD.AvoidCatchingGenericException") // 수급 예외 격리 — 스케줄러 스레드 종료 방지
    private void collectSupplyDemand(LocalDate target) {
        try {
            supplyDemandService.collectAll(target);
        } catch (Exception e) {
            log.error("[supply-demand] 수급 수집 예외 — 스케줄러 스레드 보호, 다음 실행 때 재시도", e);
        }
    }
}
