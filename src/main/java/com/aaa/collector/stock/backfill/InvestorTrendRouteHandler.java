package com.aaa.collector.stock.backfill;

import com.aaa.collector.backfill.BackfillStatus;
import com.aaa.collector.backfill.BackfillWindowResult;
import com.aaa.collector.common.gate.DomesticConfirmedWriteGuard;
import com.aaa.collector.kis.gate.KeyLeaseRegistry.LeaseSession;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.supply.InvestorTrendCollectionService;
import com.aaa.collector.stock.supply.InvestorTrendFetch;
import java.time.LocalDate;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * {@code investor_trend} data_table 라우팅 핸들러 (SPEC-COLLECTOR-BACKFILL-ROUTER-001 §B).
 *
 * <p>기존 {@link BackfillWindowExecutor} routeFetch/routePersist의 {@code case "investor_trend"} 본체를
 * 그대로 이관한다. 시장별 분기 없이 단일 서비스로 단순 위임한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InvestorTrendRouteHandler implements BackfillRouteHandler {

    private final InvestorTrendCollectionService investorTrendService;

    /** 초기 anchor C(t) 공급 (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007). */
    private final DomesticConfirmedWriteGuard confirmedWriteGuard;

    @Override
    public String dataTable() {
        return "investor_trend";
    }

    @Override
    public Object fetch(
            BackfillStatus resolved, LocalDate anchor, Stock stock, LeaseSession session)
            throws InterruptedException {
        return investorTrendService.fetchWindow(anchor, stock, session);
    }

    @Override
    public BackfillWindowResult persist(BackfillStatus status, Stock stock, Object fetchDto) {
        if (fetchDto == null) {
            log.warn(
                    "[backfill] investor_trend persistWindow 스킵 (null fetchDto) — symbol={}",
                    status.getTargetCode());
            return BackfillWindowResult.EMPTY;
        }
        if (fetchDto instanceof InvestorTrendFetch f) {
            return investorTrendService.persistWindow(stock, f);
        }
        log.warn(
                "[backfill] investor_trend persistWindow 스킵 (알 수 없는 fetchDto 타입) —"
                        + " symbol={}, type={}",
                status.getTargetCode(),
                fetchDto.getClass().getSimpleName());
        return BackfillWindowResult.EMPTY;
    }

    @Override
    public Optional<LocalDate> initialAnchor(Stock stock) {
        // SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-007: 진행점이 없는 국내 status의 첫 창은 확정 거래일 상한 C(t)에서 시작한다
        return Optional.of(
                confirmedWriteGuard.requireCeiling(
                        DomesticConfirmedWriteGuard.PATH_BACKFILL, stock.getSymbol()));
    }
}
