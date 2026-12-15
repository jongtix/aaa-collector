package com.aaa.collector.schedule;

import java.time.LocalTime;

/**
 * 8개 배치 단위의 cron·zone 공유 상수 (SPEC-COLLECTOR-CATCHUP-001 T1).
 *
 * <p>단일 소스 원칙: {@code @Scheduled} 어노테이션과 {@link com.aaa.collector.schedule.catchup.CatchUpRunner}
 * 레지스트리가 동일 값을 참조하여 드리프트를 원천 제거한다(AC-14).
 *
 * <p>인스턴스화 불필요 — cron·zone 상수는 {@code public static final String}이고, 국내 데이터 확정 시각만 {@link
 * LocalTime}이다.
 */
@SuppressWarnings("PMD.AvoidDuplicateLiterals") // zone 문자열 "Asia/Seoul"은 단일 소스 원칙 구현을 위해 의도적으로 반복
public final class BatchCrons {

    // ─── domestic-daily-chain ────────────────────────────────────────────────
    // @MX:NOTE: [AUTO] 19:00→21:00 이동 — SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-001(D-1, D-3).
    // KRX 애프터마켓(16:00~20:00) 거래가 정규 일봉에 반영된 뒤 수집하려고 애프터마켓 종료 후 21:00으로 옮겼다. 21:00은
    // 작업값이다 — 실측 정착 시각 + 15분이 21:00을 넘으면 체인 cron과 데이터 확정 시각을 함께 옮긴다(REQ-AMK-009).
    // 시·분은 아래 두 상수 한 곳에서만 정의하고 체인 cron·데이터 확정 시각·KRX 커버리지 cron을 모두 여기서 파생한다
    // (REQ-AMK-003, REQ-AMK-007). 커버리지 cron({@code market.session.CoverageRefresher})이 읽으므로
    // public이다.
    /** 국내 일봉 체인 발화 시(KST) — 체인 cron·데이터 확정 시각·KRX 커버리지 cron의 단일 소스. */
    public static final int DOMESTIC_DAILY_CHAIN_HOUR = 21;

    /** 국내 일봉 체인 발화 분(KST) — {@link #DOMESTIC_DAILY_CHAIN_HOUR}와 짝을 이룬다. */
    public static final int DOMESTIC_DAILY_CHAIN_MINUTE = 0;

    /**
     * 국내 일봉 체인 cron — 평일 21:00 KST(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-001). 컴파일 타임 상수라
     * {@code @Scheduled}에 그대로 쓸 수 있다.
     */
    public static final String DOMESTIC_DAILY_CHAIN_CRON =
            "0 " + DOMESTIC_DAILY_CHAIN_MINUTE + " " + DOMESTIC_DAILY_CHAIN_HOUR + " * * MON-FRI";

    /** 국내 일봉 배치 zone. */
    public static final String DOMESTIC_DAILY_CHAIN_ZONE = "Asia/Seoul";

    /**
     * 국내 데이터 확정 시각(KST) — 체인 cron 발화 시각과 같은 시·분(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-003). 이 시각 이전에는
     * 당일 국내 일봉·수급이 아직 적재되지 않았다고 본다. zone은 {@link #DOMESTIC_DAILY_CHAIN_ZONE}이다.
     */
    public static final LocalTime DOMESTIC_DATA_CONFIRMED_TIME =
            LocalTime.of(DOMESTIC_DAILY_CHAIN_HOUR, DOMESTIC_DAILY_CHAIN_MINUTE);

    // ─── domestic-daily run time T(R) / shared expected gauge base ───────────
    // @MX:NOTE: [AUTO] SPEC-COLLECTOR-AFTERMKT-002 M1 — 국내 일봉 실행 시각 T(R)(07:00)과 공유 게이지 기준
    // 시각(21:00)을
    // 체인 시·분 상수에서 떼어 냈다(REQ-AM2-002, REQ-AM2-010). 체인 cron은 대상일·저장 가드(M2)와 함께 옮겨야 안전하므로 이 커밋에서는
    // 21:00에 둔다 — M2가 체인 시·분을 T(R)로 옮기고 이 두 상수를 하나로 합친다. 시·분은 컴파일 타임 int 상수라 market 패키지가 읽어도
    // 의존 간선이 생기지 않는다(MdcArchitectureTest).
    /**
     * 국내 일봉 실행 시각 T(R)의 시(KST) — 확정 거래일 상한 C(t) 계산의 단일 소스(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-002).
     */
    public static final int DOMESTIC_DAILY_RUN_HOUR = 7;

    /** 국내 일봉 실행 시각 T(R)의 분(KST) — {@link #DOMESTIC_DAILY_RUN_HOUR}와 짝을 이룬다. */
    public static final int DOMESTIC_DAILY_RUN_MINUTE = 0;

    /**
     * 공유 기대 게이지({@code aaa_collector_expected_watermark_seconds{market="domestic"}}) 기준 시(KST) — 체인
     * 실행 시각과 독립이다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-010). B-8·C-1·C-3·C-4가 이 기준으로 발화 시점을 유지한다.
     */
    public static final int DOMESTIC_SHARED_EXPECTED_HOUR = 21;

    /** 공유 기대 게이지 기준 분(KST) — {@link #DOMESTIC_SHARED_EXPECTED_HOUR}와 짝을 이룬다. */
    public static final int DOMESTIC_SHARED_EXPECTED_MINUTE = 0;

    // ─── domestic-credit-balance ─────────────────────────────────────────────
    // @MX:NOTE: [AUTO] 신용잔고는 일봉 체인에서 떼어 낸 독립 트리거 — SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002(D-2).
    // 신용잔고 TR은 결제 지연(T+2~3)으로 애프터마켓 영향이 없어 체인이 21:00으로 옮겨도 19:00에 머문다. 체인 cron과
    // 별도 상수로 두어 체인 이동이 신용잔고를 끌고 가지 않게 한다.
    /** 국내 신용잔고 독립 배치 cron — 평일 19:00 KST(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002). */
    public static final String DOMESTIC_CREDIT_BALANCE_CRON = "0 0 19 * * MON-FRI";

    /** 국내 신용잔고 독립 배치 zone. */
    public static final String DOMESTIC_CREDIT_BALANCE_ZONE = "Asia/Seoul";

    // ─── overseas-daily ──────────────────────────────────────────────────────
    /** 미국 일봉 배치 cron — 평일 16:30 ET. */
    public static final String OVERSEAS_DAILY_CRON = "0 30 16 * * MON-FRI";

    /** 미국 일봉 배치 zone. */
    public static final String OVERSEAS_DAILY_ZONE = "America/New_York";

    // ─── overseas-shortsale ──────────────────────────────────────────────────
    /** 미국 공매도 배치 cron — 평일 10:00 ET. */
    public static final String OVERSEAS_SHORTSALE_CRON = "0 0 10 * * MON-FRI";

    /** 미국 공매도 배치 zone. */
    public static final String OVERSEAS_SHORTSALE_ZONE = "America/New_York";

    // ─── domestic-invest-opinion ─────────────────────────────────────────────
    /** 투자의견 배치 cron — 평일 18:00 KST. */
    public static final String DOMESTIC_INVEST_OPINION_CRON = "0 0 18 * * MON-FRI";

    /** 투자의견 배치 zone. */
    public static final String DOMESTIC_INVEST_OPINION_ZONE = "Asia/Seoul";

    // ─── domestic-financial-ratio ────────────────────────────────────────────
    /** 재무비율 배치 cron — 토요일 08:00 KST (주1회). */
    public static final String DOMESTIC_FINANCIAL_RATIO_CRON = "0 0 8 * * SAT";

    /** 재무비율 배치 zone. */
    public static final String DOMESTIC_FINANCIAL_RATIO_ZONE = "Asia/Seoul";

    // ─── macro-external ──────────────────────────────────────────────────────
    /** 외부 거시경제 지표 배치 cron — 평일 19:00 KST. */
    public static final String MACRO_EXTERNAL_CRON = "0 0 19 * * MON-FRI";

    /** 외부 거시경제 지표 배치 zone. */
    public static final String MACRO_EXTERNAL_ZONE = "Asia/Seoul";

    // ─── market-indicators ───────────────────────────────────────────────────
    /** 시장지표 묶음 배치 cron — 평일 17:05 KST(aaa-infra#105, KOREAEXIM 장주기 재시도 여유 확보). */
    public static final String MARKET_INDICATORS_CRON = "0 5 17 * * MON-FRI";

    /** 시장지표 묶음 배치 zone. */
    public static final String MARKET_INDICATORS_ZONE = "Asia/Seoul";

    // ─── usdkrw-daily ────────────────────────────────────────────────────────
    // @MX:NOTE: [AUTO] USDKRW 전용 cron — D-1 파생 근거 및 통합 배치 분리 사유
    // @MX:REASON: [AUTO] SPEC-COLLECTOR-MARKETIND-004 REQ-002 — 10:30 KST 시점에는 KOREAEXIM(11:00 확정
    // 이전 최종 게시)과 Yahoo 폴백 모두 D-1(전 거래일) 값이 이미 확정되어 있어 미확정 당일 부분바 오염(aaa-infra#104)이
    // 구조적으로 불가능하다. market-indicators(17:05, 6종)와 분리해 통합 배치·다른 6종 스케줄을 절대 건드리지 않는다.
    // @MX:NOTE: [AUTO] cron MON-FRI→TUE-SAT 전환 사유(SPEC-COLLECTOR-MARKETIND-004 후속) — 월요일 실행의
    // target=D-1=일요일은 KOREAEXIM·Yahoo 모두 데이터가 없어 MarketIndicatorSourceChain이 recordSuccess를
    // 남기지 않는다. 실행 앵커(batch_last_load)만 전진하고 소스 성공 앵커는 정지해 vmalert
    // MarketIndicatorPrimaryStale이 매주 월요일 오발한다. TUE-SAT로 전환하면 D-1이 항상 영업일(월~금)이 되어 이 헛발이
    // 구조적으로 소멸하고, 금요일 데이터를 토요일 10:30에 라이브로 추가 수집한다(기존에는 02:00 백필 갭워크 단일 의존).
    /** USDKRW 전용 배치 cron — 화~토 10:30 KST(SPEC-COLLECTOR-MARKETIND-004, D-1 파생). */
    public static final String USDKRW_DAILY_CRON = "0 30 10 * * TUE-SAT";

    /** USDKRW 전용 배치 zone. */
    public static final String USDKRW_DAILY_ZONE = "Asia/Seoul";

    // ─── domestic-etf-representative ─────────────────────────────────────────
    /** ETF 대표 종목 재계산 배치 cron — 매주 월요일 07:50 KST. */
    public static final String DOMESTIC_ETF_REPRESENTATIVE_CRON = "0 50 7 * * MON";

    /** ETF 대표 종목 재계산 배치 zone. */
    public static final String DOMESTIC_ETF_REPRESENTATIVE_ZONE = "Asia/Seoul";

    // ─── overseas-split ──────────────────────────────────────────────────────
    /** 해외 액면분할·병합 수집 배치 cron — 평일 17:00 ET. */
    public static final String OVERSEAS_SPLIT_CRON = "0 0 17 * * MON-FRI";

    /** 해외 액면분할·병합 수집 배치 zone. */
    public static final String OVERSEAS_SPLIT_ZONE = "America/New_York";

    // ─── overseas-rights ─────────────────────────────────────────────────────
    /** 해외 현금배당 수집 배치 cron — 평일 17:00 ET. */
    public static final String OVERSEAS_RIGHTS_CRON = "0 0 17 * * MON-FRI";

    /** 해외 현금배당 수집 배치 zone. */
    public static final String OVERSEAS_RIGHTS_ZONE = "America/New_York";

    // ─── corp-code ───────────────────────────────────────────────────────────
    /** DART corp_code 매핑 갱신 배치 cron — 매일 07:30 KST. */
    public static final String CORP_CODE_CRON = "0 30 7 * * *";

    /** DART corp_code 매핑 갱신 배치 zone. */
    public static final String CORP_CODE_ZONE = "Asia/Seoul";

    // ─── dart-backfill ───────────────────────────────────────────────────────
    /** DART 공시 백필 배치 cron — 매일 04:30 KST. */
    public static final String DART_BACKFILL_CRON = "0 30 4 * * *";

    /** DART 공시 백필 배치 zone. */
    public static final String DART_BACKFILL_ZONE = "Asia/Seoul";

    // ─── domestic-news ───────────────────────────────────────────────────────
    /** 국내 뉴스 제목 증분 수집 배치 cron — 평일 장중 10분 간격(09~15시 KST). */
    public static final String DOMESTIC_NEWS_CRON = "0 0/10 9-15 * * MON-FRI";

    /** 국내 뉴스 제목 증분 수집 배치 zone. */
    public static final String DOMESTIC_NEWS_ZONE = "Asia/Seoul";

    // ─── overseas-news ───────────────────────────────────────────────────────
    /** 해외 뉴스 제목 수집 배치 cron — 미국 장중 10분 간격(09~16시 ET). */
    public static final String OVERSEAS_NEWS_CRON = "0 0/10 9-16 * * MON-FRI";

    /** 해외 뉴스 제목 수집 배치 zone. */
    public static final String OVERSEAS_NEWS_ZONE = "America/New_York";

    // ─── watchlist-sync-krx ──────────────────────────────────────────────────
    /** KRX 관심종목 동기화+등급 분류 배치 cron — 매일 08:25 KST. */
    public static final String WATCHLIST_SYNC_KRX_CRON = "0 25 8 * * *";

    /** KRX 관심종목 동기화+등급 분류 배치 zone. */
    public static final String WATCHLIST_SYNC_KRX_ZONE = "Asia/Seoul";

    // ─── watchlist-sync-us ───────────────────────────────────────────────────
    /** US 관심종목 동기화+등급 분류 배치 cron — 매일 08:50 ET. */
    public static final String WATCHLIST_SYNC_US_CRON = "0 50 8 * * *";

    /** US 관심종목 동기화+등급 분류 배치 zone. */
    public static final String WATCHLIST_SYNC_US_ZONE = "America/New_York";

    private BatchCrons() {}
}
