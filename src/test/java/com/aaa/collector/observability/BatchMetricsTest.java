package com.aaa.collector.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

@DisplayName("BatchMetrics — 배치 집계 계측 (REQ-OBSV-020/021/022/023)")
class BatchMetricsTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String TARGET = "aaa_collector_batch_target_total";
    private static final String SUCCESS = "aaa_collector_batch_success_total";
    private static final String FAIL = "aaa_collector_batch_fail_total";
    private static final String SKIP = "aaa_collector_batch_skip_total";
    private static final String COMPLETENESS = "aaa_collector_batch_completeness_ratio";
    private static final String LAST_LOAD = "aaa_collector_batch_last_load_seconds";
    private static final String LAST_DATA = "aaa_collector_batch_last_data_seconds";
    private static final String SILENT_DROP = "aaa_collector_batch_silent_drops_total";
    private static final String PARSE_REJECT = "aaa_collector_batch_parse_rejections_total";
    private static final String TICKER_REUSE_SKIP = "aaa_collector_finra_ticker_reuse_skip_total";
    private static final String TICKER_REUSE_REVIEWED_SKIP =
            "aaa_collector_finra_ticker_reuse_reviewed_skip_total";

    @Nested
    @DisplayName("배치 회차 완료 기록 (REQ-OBSV-020)")
    class RecordCompletion {

        @Test
        @DisplayName("대상/성공/실패/스킵 카운터가 배치 라벨별로 누적된다")
        void accumulatesCountersByBatchLabel() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordCompletion("domestic-daily", 100, 90, 5, 5);

            assertThat(counter(registry, TARGET, "domestic-daily")).isEqualTo(100.0);
            assertThat(counter(registry, SUCCESS, "domestic-daily")).isEqualTo(90.0);
            assertThat(counter(registry, FAIL, "domestic-daily")).isEqualTo(5.0);
            assertThat(counter(registry, SKIP, "domestic-daily")).isEqualTo(5.0);
        }

        @Test
        @DisplayName("충족률 gauge = 성공/대상 (REQ-OBSV-020)")
        void completenessRatioIsSuccessOverTarget() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordCompletion("domestic-daily", 200, 150, 30, 20);

            Gauge gauge = registry.get(COMPLETENESS).tags("batch", "domestic-daily").gauge();
            assertThat(gauge.value()).isEqualTo(0.75);
        }

        @Test
        @DisplayName("대상 0건이면 충족률은 0으로 노출된다 (0 나눗셈 방지)")
        void completenessRatioIsZeroWhenNoTarget() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordCompletion("domestic-daily", 0, 0, 0, 0);

            Gauge gauge = registry.get(COMPLETENESS).tags("batch", "domestic-daily").gauge();
            assertThat(gauge.value()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("배치 라벨별로 시계열이 분리된다 (3종 수급 라벨 등)")
        void seriesSeparatedByBatchLabel() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordCompletion("domestic-supply-investor", 10, 10, 0, 0);
            metrics.recordCompletion("domestic-supply-short-sale", 10, 8, 1, 1);

            assertThat(counter(registry, SUCCESS, "domestic-supply-investor")).isEqualTo(10.0);
            assertThat(counter(registry, SUCCESS, "domestic-supply-short-sale")).isEqualTo(8.0);
        }

        @Test
        @DisplayName("per-stock 종목 라벨을 생성하지 않는다 (REQ-OBSV-022 — symbol 태그 부재)")
        void noPerStockSymbolLabel() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordCompletion("domestic-daily", 100, 100, 0, 0);

            boolean noSymbolTag =
                    registry.getMeters().stream()
                            .filter(m -> m.getId().getName().startsWith("aaa_collector_batch_"))
                            .allMatch(m -> m.getId().getTag("symbol") == null);
            assertThat(noSymbolTag).isTrue();
        }
    }

    @Nested
    @DisplayName("마지막 적재 시각 (REQ-OBSV-021)")
    class LastLoad {

        @Test
        @DisplayName("성공 적재 기록 시 last-load gauge가 KST epoch 초로 갱신된다 (ADR-009)")
        void recordsLastLoadInKstEpochSeconds() {
            Instant fixed = Instant.parse("2026-06-19T07:00:00Z"); // 16:00 KST
            Clock clock = Clock.fixed(fixed, KST);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(registry, clock, mock(BatchLastLoadRepository.class));

            metrics.recordCompletion("domestic-daily", 100, 90, 5, 5);

            Gauge gauge = registry.get(LAST_LOAD).tags("batch", "domestic-daily").gauge();
            assertThat(gauge.value()).isEqualTo((double) fixed.getEpochSecond());
        }
    }

    @Nested
    @DisplayName("Redis 성공 시각 영속화 (SPEC-COLLECTOR-WARMSTART-REDIS-001 REQ-WSR-001/003)")
    class RedisPersistence {

        @Test
        @DisplayName(
                "recordCompletion은 게이지에 stamp된 것과 동일한 epoch로 repo.save(batch, epoch)를 호출한다 (AC-1)")
        void persistsSameEpochAsGauge() {
            // Arrange
            Instant fixed = Instant.parse("2026-07-12T07:30:00Z"); // corp-code 07:30 KST 성공 stamp
            Clock clock = Clock.fixed(fixed, KST);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchLastLoadRepository repo = mock(BatchLastLoadRepository.class);
            BatchMetrics metrics = new BatchMetrics(registry, clock, repo);

            // Act
            metrics.recordCompletion("corp-code", 3976, 3976, 0, 0);

            // Assert — Redis에 기록된 epoch가 게이지 값과 동일해야 한다
            verify(repo).save("corp-code", fixed.getEpochSecond());
            Gauge gauge = registry.get(LAST_LOAD).tags("batch", "corp-code").gauge();
            assertThat(gauge.value()).isEqualTo((double) fixed.getEpochSecond());
        }

        @Test
        @DisplayName("Redis 기록이 실패해도 배치는 정상 완료되고 카운터/게이지는 갱신된다 (best-effort, AC-2)")
        void redisFailureDoesNotAbortCompletion() {
            // Arrange
            Instant fixed = Instant.parse("2026-07-12T07:30:00Z");
            Clock clock = Clock.fixed(fixed, KST);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchLastLoadRepository repo = mock(BatchLastLoadRepository.class);
            doThrow(new QueryTimeoutException("Redis 연결 실패"))
                    .when(repo)
                    .save(anyString(), anyLong());
            BatchMetrics metrics = new BatchMetrics(registry, clock, repo);

            // Act & Assert — 예외가 배치 흐름을 중단시키지 않는다
            assertThatNoException()
                    .isThrownBy(() -> metrics.recordCompletion("corp-code", 100, 90, 5, 5));

            // Assert — 카운터와 게이지는 정상 갱신
            verify(repo).save(eq("corp-code"), anyLong());
            assertThat(counter(registry, SUCCESS, "corp-code")).isEqualTo(90.0);
            Gauge gauge = registry.get(LAST_LOAD).tags("batch", "corp-code").gauge();
            assertThat(gauge.value()).isEqualTo((double) fixed.getEpochSecond());
        }
    }

    @Nested
    @DisplayName("실데이터 도착 시각 last_data (SPEC-COLLECTOR-EXPECTED-RUN-001 REQ-XR-016/017, DP-5)")
    class LastData {

        @Test
        @DisplayName("recordDataArrival 호출 시 last_data gauge가 clock의 KST epoch 초로 갱신된다")
        void recordsLastDataInKstEpochSeconds() {
            Instant fixed = Instant.parse("2026-04-20T01:00:00Z"); // 10:00 KST
            Clock clock = Clock.fixed(fixed, KST);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(registry, clock, mock(BatchLastLoadRepository.class));

            metrics.recordDataArrival("overseas-shortsale-interest");

            Gauge gauge =
                    registry.get(LAST_DATA).tags("batch", "overseas-shortsale-interest").gauge();
            assertThat(gauge.value()).isEqualTo((double) fixed.getEpochSecond());
        }

        @Test
        @DisplayName("warmDataArrival 호출 시 last_data gauge가 instant의 epochSecond로 set된다 (부팅 seed)")
        void warmSetsLastDataGaugeToEpochSecond() {
            Instant instant = Instant.parse("2026-04-15T21:00:00Z");
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.warmDataArrival("overseas-shortsale-interest", instant);

            Gauge gauge =
                    registry.get(LAST_DATA).tags("batch", "overseas-shortsale-interest").gauge();
            assertThat(gauge.value()).isEqualTo((double) instant.getEpochSecond());
        }

        @Test
        @DisplayName("recordDataArrival는 last_load gauge를 갱신하지 않는다 (실행/도착 분리)")
        void doesNotTouchLastLoad() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordDataArrival("overseas-shortsale-interest");

            boolean noLastLoad =
                    registry.getMeters().stream()
                            .noneMatch(m -> LAST_LOAD.equals(m.getId().getName()));
            assertThat(noLastLoad).isTrue();
        }
    }

    @Nested
    @DisplayName("침묵 드롭 warning 카운터 (REQ-OBSV-023, DP4 단일 카운터)")
    class SilentDrop {

        @Test
        @DisplayName("단일 누적 카운터로 침묵 드롭 건수를 증가시킨다 (사유별 라벨 없음)")
        void incrementsSingleSilentDropCounter() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordSilentDrops(3);
            metrics.recordSilentDrops(2);

            assertThat(registry.get(SILENT_DROP).counter().count()).isEqualTo(5.0);
        }

        @Test
        @DisplayName("0건 드롭은 카운터를 증가시키지 않는다")
        void zeroDropsDoesNotIncrement() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordSilentDrops(0);

            assertThat(registry.get(SILENT_DROP).counter().count()).isEqualTo(0.0);
        }
    }

    @Nested
    @DisplayName(
            "FINRA 티커 재사용 게이트 스킵 카운터 (SPEC-COLLECTOR-SHORTSALE-OVERSEAS-002 REQ-SSOG-018, AC-18)")
    class TickerReuseSkip {

        @Test
        @DisplayName("단일 누적 카운터로 게이트 제외 건수를 증가시킨다 (3건 발생 시나리오)")
        void incrementsSingleTickerReuseSkipCounter() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordTickerReuseSkips(3);

            assertThat(registry.get(TICKER_REUSE_SKIP).counter().count()).isEqualTo(3.0);
        }

        @Test
        @DisplayName("0건 제외는 카운터를 증가시키지 않는다")
        void zeroSkipsDoesNotIncrement() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordTickerReuseSkips(0);

            assertThat(registry.get(TICKER_REUSE_SKIP).counter().count()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("@PostConstruct 사전등록 — 제외가 한 번도 없어도 0 시계열이 이미 존재한다")
        void preRegistersZeroSeriesOnPostConstruct() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            // Act: 컨테이너가 빈 초기화 시점에 호출하는 진입점을 직접 호출 (Spring 컨텍스트 없이 재현)
            metrics.initTickerReuseSkipCounter();

            assertThat(registry.get(TICKER_REUSE_SKIP).counter().count()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("메터 타입이 정확히 Counter다 (Gauge _total 자동 제거 함정 회귀 가드)")
        void meterTypeIsExactlyCounter() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordTickerReuseSkips(1);

            assertThat(registry.get(TICKER_REUSE_SKIP).meter().getId().getType())
                    .isEqualTo(io.micrometer.core.instrument.Meter.Type.COUNTER);
        }
    }

    // @MX:SPEC: SPEC-COLLECTOR-SHORTSALE-OVERSEAS-004
    @Nested
    @DisplayName(
            "FINRA 판정 완료 종목 게이트 제외 카운터 (SPEC-COLLECTOR-SHORTSALE-OVERSEAS-004 REQ-SSOR-009,012)")
    class TickerReuseReviewedSkip {

        private SimpleMeterRegistry registry;
        private BatchMetrics metrics;

        @BeforeEach
        void setUpInitializedMetrics() {
            registry = new SimpleMeterRegistry();
            metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));
            // 컨테이너가 빈 초기화 시점에 호출하는 두 진입점을 직접 호출 (Spring 컨텍스트 없이 재현)
            metrics.initTickerReuseSkipCounter();
            metrics.initTickerReuseReviewedSkipCounter();
        }

        @Test
        @DisplayName("AC-10: 기록 전에도 라벨 없는 0 값 Counter 시계열이 존재한다")
        void preRegistersUnlabeledZeroCounter() {
            Counter reviewed = registry.get(TICKER_REUSE_REVIEWED_SKIP).counter();

            assertThat(reviewed.getId().getTags()).isEmpty();
            assertThat(reviewed.count()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("AC-10: 0 전달 후에도 0, 이어서 5 전달 후 5다")
        void zeroThenFiveAccumulates() {
            metrics.recordTickerReuseReviewedSkips(0);
            double afterZero = registry.get(TICKER_REUSE_REVIEWED_SKIP).counter().count();
            metrics.recordTickerReuseReviewedSkips(5);
            double afterFive = registry.get(TICKER_REUSE_REVIEWED_SKIP).counter().count();

            assertThat(afterZero).isEqualTo(0.0);
            assertThat(afterFive).isEqualTo(5.0);
        }

        @Test
        @DisplayName("AC-10: 새 카운터 기록은 기존 카운터의 값·라벨 구성에 영향을 주지 않는다")
        void reviewedRecordingDoesNotTouchExistingCounter() {
            metrics.recordTickerReuseReviewedSkips(5);

            Counter existing = registry.get(TICKER_REUSE_SKIP).counter();
            assertThat(existing.count()).isEqualTo(0.0);
            assertThat(existing.getId().getTags()).isEmpty();
        }

        @Test
        @DisplayName(
                "AC-13: 기존 카운터 상수는 aaa_collector_finra_ticker_reuse_skip_total 그대로이고 새 카운터와 이름이 다르다")
        void existingCounterNameUnchanged() {
            assertThat(BatchMetrics.TICKER_REUSE_SKIP_NAME)
                    .isEqualTo("aaa_collector_finra_ticker_reuse_skip_total");
            assertThat(BatchMetrics.TICKER_REUSE_REVIEWED_SKIP_NAME)
                    .isEqualTo(TICKER_REUSE_REVIEWED_SKIP)
                    .isNotEqualTo(BatchMetrics.TICKER_REUSE_SKIP_NAME);
        }
    }

    @Nested
    @DisplayName("파싱 거부 카운터 (REQ-SSD-009 — last_load 독립)")
    class ParseRejections {

        @Test
        @DisplayName("배치 라벨별로 파싱 거부 건수를 누적한다")
        void accumulatesByBatchLabel() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordParseRejections("overseas-shortsale-backfill", 3);
            metrics.recordParseRejections("overseas-shortsale-backfill", 2);
            metrics.recordParseRejections("overseas-shortsale-daily", 1);

            assertThat(counter(registry, PARSE_REJECT, "overseas-shortsale-backfill"))
                    .isEqualTo(5.0);
            assertThat(counter(registry, PARSE_REJECT, "overseas-shortsale-daily")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("0건 호출도 시계열을 0으로 등록한다 (계측 연결 노출)")
        void zeroRegistersSeries() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordParseRejections("overseas-shortsale-backfill", 0);

            assertThat(counter(registry, PARSE_REJECT, "overseas-shortsale-backfill"))
                    .isEqualTo(0.0);
        }

        @Test
        @DisplayName("파싱 거부 카운터는 last_load gauge를 갱신하지 않는다 (독립 시계열)")
        void doesNotTouchLastLoad() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.recordParseRejections("overseas-shortsale-backfill", 4);

            boolean noLastLoad =
                    registry.getMeters().stream()
                            .noneMatch(m -> LAST_LOAD.equals(m.getId().getName()));
            assertThat(noLastLoad).isTrue();
        }
    }

    @Nested
    @DisplayName("warm-start API (REQ-001/002/003)")
    class WarmStart {

        @Test
        @DisplayName("warmLastLoad 호출 시 last_load_seconds gauge가 instant의 epochSecond로 set된다")
        void setsLastLoadGaugeToEpochSecond() {
            Instant instant = Instant.parse("2026-06-24T01:00:00Z"); // 10:00 KST
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.warmLastLoad("domestic-daily", instant);

            Gauge gauge = registry.get(LAST_LOAD).tags("batch", "domestic-daily").gauge();
            assertThat(gauge.value()).isEqualTo((double) instant.getEpochSecond());
        }

        @Test
        @DisplayName("warmLastLoad는 completeness gauge와 카운터를 변경하지 않는다")
        void doesNotTouchCompletenessOrCounters() {
            Instant instant = Instant.parse("2026-06-24T01:00:00Z");
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.warmLastLoad("domestic-daily", instant);

            // Arrange: completeness gauge and counters should not exist after warm-start only
            Set<String> counterNames = Set.of(TARGET, SUCCESS, FAIL, SKIP);
            boolean noCompleteness =
                    registry.getMeters().stream()
                            .noneMatch(m -> COMPLETENESS.equals(m.getId().getName()));
            boolean noCounters =
                    registry.getMeters().stream()
                            .map(m -> m.getId().getName())
                            .noneMatch(counterNames::contains);
            assertThat(noCompleteness).isTrue();
            assertThat(noCounters).isTrue();
        }

        @Test
        @DisplayName("warmLastLoad 재호출 시 새 값으로 덮어쓴다 (멱등)")
        void overwritesWithNewValueOnSecondCall() {
            Instant first = Instant.parse("2026-06-24T01:00:00Z");
            Instant second = Instant.parse("2026-06-24T07:00:00Z");
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.warmLastLoad("domestic-daily", first);
            metrics.warmLastLoad("domestic-daily", second);

            Gauge gauge = registry.get(LAST_LOAD).tags("batch", "domestic-daily").gauge();
            assertThat(gauge.value()).isEqualTo((double) second.getEpochSecond());
        }

        @Test
        @DisplayName("warmLastLoad는 신규 메트릭 이름을 등록하지 않는다")
        void doesNotRegisterNewMetricNames() {
            Instant instant = Instant.parse("2026-06-24T01:00:00Z");
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            BatchMetrics metrics =
                    new BatchMetrics(
                            registry,
                            Clock.systemDefaultZone(),
                            mock(BatchLastLoadRepository.class));

            metrics.warmLastLoad("domestic-daily", instant);

            Set<String> knownNames =
                    Set.of(
                            TARGET,
                            SUCCESS,
                            FAIL,
                            SKIP,
                            COMPLETENESS,
                            LAST_LOAD,
                            LAST_DATA,
                            SILENT_DROP,
                            PARSE_REJECT);
            boolean onlyKnownNames =
                    registry.getMeters().stream()
                            .map(m -> m.getId().getName())
                            .filter(name -> name.startsWith("aaa_collector_batch_"))
                            .allMatch(knownNames::contains);
            assertThat(onlyKnownNames).isTrue();
        }
    }

    private static double counter(SimpleMeterRegistry registry, String name, String batch) {
        return registry.get(name).tags("batch", batch).counter().count();
    }
}
