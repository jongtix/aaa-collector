package com.aaa.collector.market.session;

import com.aaa.collector.common.gate.MarketOpenGate;
import com.aaa.collector.kis.websocket.KisMarketSchedule;
import com.aaa.collector.market.calendar.CalendarCode;
import com.aaa.collector.market.calendar.MarketCalendar;
import com.aaa.collector.market.calendar.MarketCalendarRepository;
import com.aaa.collector.schedule.BatchCrons;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 시장 세션 상태 게이트 (REQ-OBSV-030/033/034/003).
 *
 * <p>두 gauge를 Micrometer에 등록하고 {@code /actuator/prometheus}로 노출한다.
 *
 * <ul>
 *   <li>{@value #MARKET_OPEN_NAME} — 시장 세션 게이트 (장중 1 / 휴장·장외 0)
 *   <li>{@value #GATE_LAST_UPDATE_NAME} — 마지막 성공 갱신 시각 (KST epoch 초, 0=미갱신)
 * </ul>
 *
 * <p>캘린더 로드 뒤에는 기대 시리즈 두 개를 더 노출한다 — 공유 게이지 {@value #EXPECTED_WATERMARK_NAME}(21:00 기준)과 국내 일봉 기대
 * 시리즈 {@value #EXPECTED_WATERMARK_DAILY_NAME}(확정 거래일 상한 C(t), 계산 불가 시 absent —
 * SPEC-COLLECTOR-AFTERMKT-002).
 *
 * <h2>게이트 판정 의미론</h2>
 *
 * <ul>
 *   <li><b>부팅 후 미설정(boot-unset)</b>: 캘린더 미로드 상태에서는 {@link KisMarketSchedule#isDomesticOpen} 결과만으로
 *       판정한다. 이는 "캘린더 없어서 무조건 0"이 갭 알림을 부당 억제하는 침묵 장애를 방지한다(REQ-OBSV-030).
 *   <li><b>캘린더 로드 후</b>: {@code isDomesticOpen AND opnd_yn=Y} AND 조건으로 판정한다. 오늘 날짜가 캘린더에 없으면
 *       schedule-only 폴백(갭 알림 부당 억제 방지).
 *   <li><b>갱신 실패 시(REQ-OBSV-033)</b>: 직전 캘린더를 유지한다. {@link #updateCalendar(Map)}은 성공 시에만 호출되므로 실패 시
 *       상태가 변경되지 않는다. last-update도 갱신하지 않는다.
 * </ul>
 */
// @MX:ANCHOR: [AUTO] 시장 세션 게이트 — MarketSessionGateRefresher + prometheus 스크랩에서 fan_in >= 3
// @MX:REASON: SPEC-COLLECTOR-OBSV-001 REQ-OBSV-030/033/034 — 갱신(refresher) + 읽기(prometheus) + 억제
// 로직에서
// 사용
// @MX:SPEC: SPEC-COLLECTOR-OBSV-001
@Slf4j
@Component
public class MarketSessionGate implements MarketOpenGate {

    /** 시장 세션 게이트 gauge 이름 (장중 1 / 휴장·장외 0). */
    public static final String MARKET_OPEN_NAME = "aaa_collector_market_open";

    /** 마지막 캘린더 갱신 시각 gauge 이름 (KST epoch 초; 0 = 미갱신). */
    public static final String GATE_LAST_UPDATE_NAME =
            "aaa_collector_market_gate_last_update_seconds";

    /** 데이터 워터마크 expected 게이지 이름 (SPEC-OBSV-WATERMARK-001 REQ-WM-006/007/008). */
    public static final String EXPECTED_WATERMARK_NAME = "aaa_collector_expected_watermark_seconds";

    /**
     * 국내 일봉 기대 시리즈 이름(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-009) — 미국 일봉 전용 기대 게이지({@link
     * UsMarketSessionGate#EXPECTED_WATERMARK_DAILY_NAME})와 같은 메트릭에 {@code market="domestic"} 시리즈를
     * 더한다. 시장당 시리즈가 하나라 룰의 {@code on(market)} 조인 유일성이 유지된다.
     */
    public static final String EXPECTED_WATERMARK_DAILY_NAME =
            "aaa_collector_expected_watermark_daily_seconds";

    /**
     * 국내 일봉 기대 시리즈 등록/해제 동기화 cron — 매분. C(t)의 계산 가능 여부는 캘린더 갱신 없이 시각만 흘러도 바뀐다(예: 누락된 토요일을 평가하기 시작하는
     * 순간) — 그때 시리즈를 진성 absent로 만들려고 주기적으로 맞춘다(REQ-AM2-009).
     */
    static final String DAILY_EXPECTED_SYNC_CRON = "0 * * * * *";

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /**
     * 공유 게이지 기준 시각(21:00 KST) — 공유 expected 거래일 기준(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-010).
     *
     * <p>체인 실행 시각과 독립인 {@link BatchCrons#DOMESTIC_SHARED_EXPECTED_HOUR}·{@link
     * BatchCrons#DOMESTIC_SHARED_EXPECTED_MINUTE}에서 만든다 — 체인이 07:00으로 옮겨도 B-8·C-1·C-3·C-4의 발화 시점은
     * 그대로다. {@code BatchCrons}의 {@code LocalTime} 필드를 직접 읽으면 {@code market → schedule} 런타임 의존이 생겨
     * 기존 {@code schedule → market} 의존과 순환한다(MdcArchitectureTest). 시·분은 컴파일 타임 {@code int} 상수라
     * 바이트코드에 인라인되어 의존이 생기지 않는다.
     */
    private static final LocalTime SHARED_EXPECTED_BASE_TIME =
            LocalTime.of(
                    BatchCrons.DOMESTIC_SHARED_EXPECTED_HOUR,
                    BatchCrons.DOMESTIC_SHARED_EXPECTED_MINUTE);

    /** expected watermark 후방 탐색 상한 — 캘린더 lookback(N=14)을 상회하는 안전 마진(MI-04). */
    private static final int MAX_LOOKBACK_DAYS = 20;

    private final MeterRegistry registry;
    private final KisMarketSchedule marketSchedule;
    private final Clock clock;
    private final MarketCalendarRepository marketCalendarRepository;

    /** 국내 일봉 실행 시각 T(R)(KST) — 확정 거래일 상한 C(t) 계산에만 쓴다(공유 게이지와 무관, REQ-AM2-010). */
    private final LocalTime domesticRunTime;

    /**
     * KIS opnd_yn 캘린더 캐시. null = boot-unset(미로드). 로드 후 실패 시 이전 캐시 유지(REQ-OBSV-033). LocalDate →
     * true(개장) / false(휴장).
     */
    private final AtomicReference<Map<LocalDate, Boolean>> calendarRef =
            new AtomicReference<>(null);

    /** 마지막 성공 갱신 시각 (KST epoch 초; 0 = 미갱신). */
    private final AtomicLong lastUpdateEpoch = new AtomicLong(0L);

    /**
     * 첫 캘린더 로드 시도 종료 신호(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-008) — 성공·실패와 무관하게 첫 시도가 끝나면 열린다. 캐치업의
     * 국내 체인 재실행이 이 신호를 기다린다.
     */
    private final CountDownLatch firstCalendarLoadAttempt = new CountDownLatch(1);

    /**
     * KRX expected watermark 게이지 핸들. null = 미등록(캘린더 미로드, REQ-WM-008 진성 absent). {@link
     * #updateCalendar}에서 캘린더가 최초로 로드되면 등록된다.
     */
    private final AtomicReference<Gauge> expectedWatermarkGaugeRef = new AtomicReference<>(null);

    /**
     * 국내 일봉 기대 시리즈({@value #EXPECTED_WATERMARK_DAILY_NAME}{@code {market="domestic"}}) 핸들. null =
     * 미등록(C(t) 계산 불가 — 캘린더 미로드 포함, REQ-AM2-009 진성 absent). {@link
     * #syncDomesticDailyExpectedWatermark()}가 계산 가능 여부에 따라 등록/해제한다.
     */
    private final AtomicReference<Gauge> domesticDailyExpectedGaugeRef =
            new AtomicReference<>(null);

    /**
     * 생성자. 두 gauge를 registry에 즉시 등록한다 — KIS API 호출 없음(REQ-OBSV-030). {@value
     * #EXPECTED_WATERMARK_NAME}은 캘린더가 로드되기 전까지 진성 absent를 유지해야 하므로({@link #updateCalendar}) 지연
     * 등록한다(REQ-WM-008). {@code registry}는 이 지연 등록/해제를 위해 필드로 보유한다(EI_EXPOSE_REP2 — market.session
     * 패키지 예외목록 등재, SPEC-OBSV-WATERMARK-001).
     *
     * @param registry Micrometer 레지스트리
     * @param marketSchedule 장중 시간 판정 컴포넌트
     * @param clock 시계 (테스트 고정 시계 주입용)
     * @param marketCalendarRepository {@code market_calendar}(KRX) 조회용 리포지토리({@code
     *     isOpenDayStrict} 전용, SPEC-COLLECTOR-CALENDAR-001 TASK-009)
     */
    @Autowired
    public MarketSessionGate(
            MeterRegistry registry,
            KisMarketSchedule marketSchedule,
            Clock clock,
            MarketCalendarRepository marketCalendarRepository) {
        this(
                registry,
                marketSchedule,
                clock,
                marketCalendarRepository,
                LocalTime.of(
                        BatchCrons.DOMESTIC_DAILY_CHAIN_HOUR,
                        BatchCrons.DOMESTIC_DAILY_CHAIN_MINUTE));
    }

    /**
     * 실행 시각 T(R)을 직접 받는 생성자 — 테스트가 실행 시각을 바꿔 공유 게이지와의 분리를 검증하는 데 쓴다(AC-AM2-010). 프로덕션은 {@link
     * BatchCrons#DOMESTIC_DAILY_CHAIN_HOUR} 값을 넘기는 공개 생성자를 쓴다.
     *
     * @param domesticRunTime 국내 일봉 실행 시각 T(R)(KST)
     */
    MarketSessionGate(
            MeterRegistry registry,
            KisMarketSchedule marketSchedule,
            Clock clock,
            MarketCalendarRepository marketCalendarRepository,
            LocalTime domesticRunTime) {
        this.registry = registry;
        this.marketSchedule = marketSchedule;
        this.clock = clock;
        this.marketCalendarRepository = marketCalendarRepository;
        this.domesticRunTime = domesticRunTime;

        Gauge.builder(MARKET_OPEN_NAME, this, MarketSessionGate::computeMarketOpen)
                .description("시장 세션 게이트 — 장중 1, 휴장·장외 0 (REQ-OBSV-030)")
                .register(registry);

        Gauge.builder(GATE_LAST_UPDATE_NAME, lastUpdateEpoch, AtomicLong::doubleValue)
                .description("시장 세션 게이트 마지막 갱신 시각 KST epoch 초; 0=미갱신 (REQ-OBSV-034)")
                .register(registry);
    }

    /**
     * KIS 휴장일 캘린더를 캐시하고 last-update를 현재 시각으로 갱신한다.
     *
     * <p>성공적인 KIS 응답 처리 후에만 호출된다. 실패 시 호출하지 않으면 이전 캐시가 그대로 유지된다(REQ-OBSV-033).
     *
     * @param calendar 날짜 → 개장 여부(true=Y, false=N) 맵
     */
    public void updateCalendar(Map<LocalDate, Boolean> calendar) {
        calendarRef.set(Map.copyOf(calendar));
        lastUpdateEpoch.set(clock.instant().getEpochSecond());
        registerExpectedWatermarkIfAbsent();
        syncDomesticDailyExpectedWatermark();
        log.info(
                "시장 세션 게이트 캘린더 갱신 완료 — dates={}, lastUpdate={}",
                calendar.size(),
                lastUpdateEpoch.get());
    }

    /** 캘린더 로드 시도가 끝났음을 알린다(성공·실패 무관, REQ-AM2-008). 첫 호출만 의미가 있고 이후 호출은 무해하다. */
    public void markCalendarLoadAttemptFinished() {
        firstCalendarLoadAttempt.countDown();
    }

    @Override
    public boolean awaitFirstCalendarLoadAttempt(Duration timeout) {
        try {
            return firstCalendarLoadAttempt.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 캘린더가 최초로 로드된 시점에 {@value #EXPECTED_WATERMARK_NAME} 게이지를 등록한다(REQ-WM-008).
     *
     * <p>캘린더는 로드 후 실패해도 이전 값을 유지하므로(REQ-OBSV-033) 일단 등록되면 이후 다시 해제되지 않는다.
     */
    private void registerExpectedWatermarkIfAbsent() {
        if (expectedWatermarkGaugeRef.get() != null) {
            return;
        }
        Gauge gauge =
                Gauge.builder(
                                EXPECTED_WATERMARK_NAME,
                                this,
                                MarketSessionGate::computeExpectedWatermarkEpoch)
                        .tags(Tags.of("market", "domestic"))
                        .description(
                                "KRX 데이터 확정 시각(21:00 KST)이 지난 가장 최근 개장일의 KST 자정 epoch 초; 캘린더 미로드 시"
                                        + " 게이지 자체가 absent (REQ-WM-006/008, SPEC-COLLECTOR-AFTERMKT-001"
                                        + " REQ-AMK-006)")
                        .register(registry);
        expectedWatermarkGaugeRef.set(gauge);
    }

    /**
     * KRX expected watermark(데이터 확정 시각 21:00 KST가 지난 가장 최근 개장일)를 KST 자정 epoch 초로 계산한다(REQ-WM-006,
     * stateless).
     *
     * <p>오늘이 공유 게이지 기준 시각({@link #SHARED_EXPECTED_BASE_TIME}, 21:00 KST) 이전이면 전날부터, 이후면 오늘부터 역방향으로
     * 개장일을 탐색한다(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-006, SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-010).
     * {@value #MAX_LOOKBACK_DAYS}일 이내 개장일을 찾지 못하면 탐색 시작일을 그대로 반환한다(방어적 상한).
     *
     * <p>이 게이지는 캘린더가 로드된 이후에만 등록되므로({@link #registerExpectedWatermarkIfAbsent}) 호출 시점에 {@link
     * #computeExpectedTradeDate}가 {@code null}을 반환하는 경우는 없다.
     */
    private double computeExpectedWatermarkEpoch() {
        LocalDate candidate = computeExpectedTradeDate();
        return candidate == null ? Double.NaN : candidate.atStartOfDay(KST).toEpochSecond();
    }

    /**
     * KRX expected watermark의 기준 거래일을 계산한다(REQ-WM-006/010 — 커버리지 게이지의 분모 기준일로도 재사용).
     *
     * <p>기준 시각은 공유 게이지 기준 시각(21:00 KST)이다(SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-006). 이 기준은 국내 일봉 체인
     * 실행 시각과 독립이다 — 공유 게이지를 쓰는 B-8·C-1·C-3·C-4의 발화 시점을 체인 이동과 무관하게 유지한다(SPEC-COLLECTOR-AFTERMKT-002
     * REQ-AM2-010). 국내 일봉 확정 상한은 {@link #confirmedTradeDate()}가 따로 계산한다. 정규장 개폐 판정({@link
     * KisMarketSchedule#isDomesticOpen})은 별개라 이 기준과 무관하다.
     *
     * @return 공유 게이지 기준 시각(21:00 KST)이 지난 가장 최근 개장일. 캘린더 미로드(boot-unset) 상태면 {@code
     *     null}(REQ-WM-008 근사)
     */
    public LocalDate computeExpectedTradeDate() {
        if (calendarRef.get() == null) {
            return null;
        }
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(KST);
        LocalDate candidate =
                now.toLocalTime().isBefore(SHARED_EXPECTED_BASE_TIME)
                        ? now.toLocalDate().minusDays(1)
                        : now.toLocalDate();
        for (int i = 0; i < MAX_LOOKBACK_DAYS && !isOpenDay(candidate); i++) {
            candidate = candidate.minusDays(1);
        }
        return candidate;
    }

    /**
     * 지정 날짜가 KIS 캘린더 기준 개장일인지 반환한다 (배치 수집 게이트 전용).
     *
     * <p>판정 규칙:
     *
     * <ul>
     *   <li>캘린더 미로드(boot-unset): {@code true} 반환 — 수집 억제 방향 오류 방지
     *   <li>캘린더에 해당 날짜 없음: {@code true} 반환 — stale 캘린더가 수집을 막지 않도록
     *   <li>캘린더에 해당 날짜 있음: {@code opnd_yn} 값 반환
     * </ul>
     *
     * <p><b>정책 비대칭 주의</b>: {@link #computeMarketOpen()}는 gauge 전용(schedule-only fallback)이고 이 메서드는
     * 배치용(fail-open). 두 메서드는 목적이 다르므로 정책이 다름 — 의도된 설계.
     *
     * <p>동시성: {@code calendarRef.get()}의 happens-before 보장으로 {@code Map} 가시성 OK. {@link
     * #updateCalendar}가 {@code Map.copyOf()}로 불변 복사본을 전달하므로 read-only 사용 안전.
     *
     * @param date 판정할 날짜 (KST)
     * @return 개장일이면 {@code true}, 휴장일이면 {@code false}
     */
    @Override
    public boolean isOpenDay(LocalDate date) {
        Map<LocalDate, Boolean> calendar = calendarRef.get();
        return calendar == null || calendar.getOrDefault(date, Boolean.TRUE);
    }

    /**
     * {@code market_calendar}(KRX)를 게이트 캐시가 아니라 직접 조회한다(SPEC-COLLECTOR-CALENDAR-001
     * REQ-CAL-032/-038, TASK-009). 게이트 캐시 범위(오늘−14~오늘+20) 밖의 과거·미래 날짜도 조회 가능하며, 행이 없으면 fail-open이
     * 아니라 "모름"({@link Optional#empty()})을 반환한다 — {@link #isOpenDay(LocalDate)}와는 계약이 다르다.
     *
     * @param date 판정할 날짜(제한 없음)
     * @return 행이 있으면 {@code Optional.of(is_open)}, 없으면 {@link Optional#empty()}
     */
    @Override
    public Optional<Boolean> isOpenDayStrict(LocalDate date) {
        return marketCalendarRepository
                .findByCalendarCodeAndCalDate(CalendarCode.KRX, date)
                .map(MarketCalendar::isOpen);
    }

    /**
     * 현재 시각 기준 국내 장이 열려 있는지 반환한다 (REQ-WSREC-020/021).
     *
     * <p>판정 순서:
     *
     * <ol>
     *   <li>{@code isDomesticOpen(now)} — 스케줄(평일 08:55~15:35 KST) 판정
     *   <li>캘린더 미로드(boot-unset): schedule 결과만 반환 — fail-open(REQ-WSREC-030)
     *   <li>캘린더 로드됨: 오늘 날짜가 캘린더에 있으면 AND, 없으면 schedule-only 폴백
     * </ol>
     *
     * <p>boot-unset 시 평일 공휴일에 {@code true}를 반환할 수 있으나 빈 구독으로 무해하며 수용된 트레이드오프다(REQ-WSREC-030).
     */
    @Override
    public boolean isMarketOpenNow() {
        ZonedDateTime now = ZonedDateTime.now(clock);
        boolean scheduleOpen = marketSchedule.isDomesticOpen(now);

        Map<LocalDate, Boolean> calendar = calendarRef.get();
        if (calendar == null) {
            // boot-unset: schedule-only fail-open (갭 알림 부당 억제 방지, REQ-WSREC-030)
            return scheduleOpen;
        }

        // 캘린더에 오늘이 없으면 schedule-only 폴백 (stale 캘린더가 수집 억제하지 않도록)
        LocalDate today = now.withZoneSameInstant(KST).toLocalDate();
        boolean calendarOpen = calendar.getOrDefault(today, Boolean.TRUE);
        return scheduleOpen && calendarOpen;
    }

    /**
     * 현재 시각의 국내 일봉 확정 거래일 상한 C(t)를 게이트 캐시 캘린더로 계산한다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-001/006).
     *
     * <p>{@link #isOpenDay(LocalDate)}의 fail-open을 쓰지 않는다 — 계산은 {@link
     * DomesticConfirmedTradeDateCalculator} 한 곳에서 하고, 평가한 날짜가 캐시에 없으면 계산 불가다. 게이트 캐시
     * 범위(오늘−14~오늘+20) 안에서 평가가 끝나는 것이 정상 상태다.
     *
     * @return C(t). 캘린더 미로드이거나 평가 날짜가 캐시에 없으면 {@link Optional#empty()}
     */
    @Override
    public Optional<LocalDate> confirmedTradeDate() {
        return DomesticConfirmedTradeDateCalculator.compute(
                ZonedDateTime.now(clock).withZoneSameInstant(KST).toLocalDateTime(),
                domesticRunTime,
                calendarRef.get());
    }

    /**
     * 국내 일봉 기대 시리즈({@value #EXPECTED_WATERMARK_DAILY_NAME}{@code {market="domestic"}})를 C(t) 계산 가능
     * 여부에 맞춰 등록하거나 해제한다(SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-009).
     *
     * <p>계산 불가(캘린더 미로드 포함)면 시리즈를 진성 absent로 둔다 — 그동안 B-1·B-4·B-5는 빈 결과로 울리지 않으므로 그 상태는 건너뜀 카운터가 따로
     * 드러낸다(REQ-AM2-006·011). 캘린더 갱신 때와 {@value #DAILY_EXPECTED_SYNC_CRON} 주기로 호출된다. 등록·해제가 겹쳐도
     * Micrometer 등록은 같은 id에 같은 미터를 돌려주므로 무해하고, 어긋난 상태는 다음 주기에 맞춰진다.
     */
    @Scheduled(cron = DAILY_EXPECTED_SYNC_CRON, zone = "Asia/Seoul")
    public void syncDomesticDailyExpectedWatermark() {
        boolean computable = confirmedTradeDate().isPresent();
        Gauge existing = domesticDailyExpectedGaugeRef.get();
        if (computable && existing == null) {
            Gauge gauge =
                    Gauge.builder(
                                    EXPECTED_WATERMARK_DAILY_NAME,
                                    this,
                                    MarketSessionGate::computeDomesticDailyExpectedEpoch)
                            .tags(Tags.of("market", "domestic"))
                            .description(
                                    "국내 일봉 확정 거래일 상한 C(t)(실행 시각 T(R)이 지난 가장 최근 개장일의 직전 개장일)의 KST 자정"
                                            + " epoch 초; C(t) 계산 불가(캘린더 미로드·날짜 누락) 시 시리즈 absent"
                                            + " (SPEC-COLLECTOR-AFTERMKT-002 REQ-AM2-009)")
                            .register(registry);
            domesticDailyExpectedGaugeRef.set(gauge);
            log.info("국내 일봉 기대 시리즈 등록 — C(t) 계산 가능");
        } else if (!computable && existing != null) {
            registry.remove(existing);
            domesticDailyExpectedGaugeRef.set(null);
            log.warn("국내 일봉 기대 시리즈 해제 — C(t) 계산 불가(캘린더 미로드 또는 평가 날짜 누락)");
        }
    }

    /** 국내 일봉 기대 시리즈 값 — C(t)의 KST 자정 epoch 초. 동기화 사이에 계산 불가가 되면 NaN(다음 동기화에서 해제된다). */
    private double computeDomesticDailyExpectedEpoch() {
        return confirmedTradeDate()
                .map(date -> (double) date.atStartOfDay(KST).toEpochSecond())
                .orElse(Double.NaN);
    }

    /**
     * 현재 시각 기준 시장 개방 여부를 계산한다 (gauge 조회 시 Micrometer가 호출).
     *
     * <p>{@link #isMarketOpenNow()}에 위임하여 단일 판정 로직을 보장한다(REQ-WSREC-021).
     */
    private double computeMarketOpen() {
        return isMarketOpenNow() ? 1.0 : 0.0;
    }
}
