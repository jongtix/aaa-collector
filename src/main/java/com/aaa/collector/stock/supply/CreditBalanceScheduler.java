package com.aaa.collector.stock.supply;

import com.aaa.collector.schedule.BatchCrons;
import java.time.LocalDate;
import java.time.ZoneId;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 국내 신용잔고 독립 수집 스케줄러 (SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002).
 *
 * <p>평일 19:00 KST({@link BatchCrons#DOMESTIC_CREDIT_BALANCE_CRON}) — 일봉 체인에서 떼어 낸 독립 트리거다. 신용잔고 TR은
 * 결제 지연(T+2~3)으로 애프터마켓 영향이 없어 체인 cron과 무관하게 이 시각에 수집한다(D-2).
 *
 * <p>{@code fixedDelay}/{@code fixedRate} 미사용 — Virtual Threads 버그 회피(ADR-008).
 *
 * <p>예외 처리: 신용잔고 수집 예외는 진입점({@link DomesticSupplyDemandCollectionService#collectCreditBalance})이 종
 * 단위로 이미 격리한다. 그 밖의 예외(개장일 판정·종목 조회 실패)는 이 메서드가 삼키지 않는다 — 뒤따르는 단계가 없으므로 격리할 대상이 없고, Spring 스케줄러의 기본
 * 오류 처리기가 로그를 남기며 다음 발화는 그대로 일어난다. CatchUp 재실행 경로는 {@code CatchUpRunner.runWithTimeout}이 예외를 받아 로그로
 * 남긴다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CreditBalanceScheduler {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final DomesticSupplyDemandCollectionService supplyDemandService;

    /** 신용잔고 수집 배치 진입점. */
    @Scheduled(
            cron = BatchCrons.DOMESTIC_CREDIT_BALANCE_CRON,
            zone = BatchCrons.DOMESTIC_CREDIT_BALANCE_ZONE)
    public void collectCreditBalance() {
        LocalDate today = LocalDate.now(KST);
        log.info("[credit-balance] 수집 배치 시작 — {}", today);
        supplyDemandService.collectCreditBalance(today);
    }
}
