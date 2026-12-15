package com.aaa.collector.schedule;

import static org.assertj.core.api.Assertions.assertThat;

import com.aaa.collector.market.session.CoverageRefresher;
import com.aaa.collector.stock.supply.correction.ShortSaleDomesticCorrectionScheduler;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Objects;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

/**
 * 국내 배치 발화 순서 고정 (SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-004(a), SPEC-COLLECTOR-AFTERMKT-002
 * REQ-AM2-002/012).
 *
 * <p>아침: 체인(07:00) &lt; KRX 커버리지(07:35). 저녁: 신용잔고(19:00) &lt; SSVC 정정(20:00). 체인은 다음 개장일 07:00으로
 * 옮겨져 SSVC와 같은 날 저녁에 겹치지 않으며, SSVC 완료를 기다리지 않는 독립 트리거다.
 */
@DisplayName("국내 배치 발화 순서 (SPEC-COLLECTOR-AFTERMKT-001 AC-004a, SPEC-COLLECTOR-AFTERMKT-002)")
class ScheduleOrderingTest {

    /** 기준 개장일 0시 — 2026-06-22(월). 각 cron의 당일 첫 발화 시각을 구하는 기준점이다. */
    private static final LocalDateTime MONDAY_MIDNIGHT = LocalDateTime.of(2026, 6, 22, 0, 0);

    private static final String SSVC_CRON_PLACEHOLDER_PREFIX =
            "${aaa.shortsale-domestic.correction.cron:";

    private static LocalTime firstFireOnMonday(String cron) {
        LocalDateTime next = CronExpression.parse(cron).next(MONDAY_MIDNIGHT);
        return Objects.requireNonNull(next, "발화 시각 없음: " + cron).toLocalTime();
    }

    /** KRX 커버리지 cron — package-private 상수 대신 public 진입점의 {@code @Scheduled} 값을 읽는다. */
    private static String krxCoverageCron() throws NoSuchMethodException {
        Method refresh = CoverageRefresher.class.getMethod("refreshKrxCoverage");
        return refresh.getAnnotation(Scheduled.class).cron();
    }

    private static String ssvcDefaultCron() throws NoSuchMethodException {
        Method run = ShortSaleDomesticCorrectionScheduler.class.getMethod("run");
        String placeholder = run.getAnnotation(Scheduled.class).cron();
        assertThat(placeholder).startsWith(SSVC_CRON_PLACEHOLDER_PREFIX).endsWith("}");
        return placeholder.substring(
                SSVC_CRON_PLACEHOLDER_PREFIX.length(), placeholder.length() - 1);
    }

    @Nested
    @DisplayName("발화 순서 (AC-004a 1)")
    class FireOrder {

        @Test
        @DisplayName("체인 07:00 < 커버리지 07:35 — 아침 발화 시각이 엄격히 증가한다")
        void chainBeforeCoverage() throws NoSuchMethodException {
            // Arrange
            LocalTime chain = firstFireOnMonday(BatchCrons.DOMESTIC_DAILY_CHAIN_CRON);
            LocalTime coverage = firstFireOnMonday(krxCoverageCron());

            // Assert
            assertThat(chain).isEqualTo(LocalTime.of(7, 0)).isBefore(coverage);
            assertThat(coverage).isEqualTo(LocalTime.of(7, 35));
        }

        @Test
        @DisplayName("신용잔고 19:00 < SSVC 20:00 — 저녁 발화 시각이 엄격히 증가한다")
        void creditBalanceBeforeSsvc() throws NoSuchMethodException {
            // Arrange
            LocalTime creditBalance = firstFireOnMonday(BatchCrons.DOMESTIC_CREDIT_BALANCE_CRON);
            LocalTime ssvc = firstFireOnMonday(ssvcDefaultCron());

            // Assert
            assertThat(creditBalance).isEqualTo(LocalTime.of(19, 0)).isBefore(ssvc);
            assertThat(ssvc).isEqualTo(LocalTime.of(20, 0));
        }
    }

    @Nested
    @DisplayName("SSVC cron 무변경 (AC-004a 2)")
    class SsvcUnchanged {

        @Test
        @DisplayName("SSVC 정정 배치 cron 기본값은 '0 0 20 * * *' 그대로다")
        void ssvcDefaultCronUnchanged() throws NoSuchMethodException {
            assertThat(ssvcDefaultCron()).isEqualTo("0 0 20 * * *");
        }
    }

    @Nested
    @DisplayName("체인의 SSVC 비의존 (AC-004a 3)")
    class ChainIndependentOfSsvc {

        @Test
        @DisplayName("체인 진입점 소스는 SSVC 스케줄러·T0R 게이트 저장소를 참조하지 않는다")
        void chainSourceHasNoSsvcDependency() throws IOException {
            String source =
                    Files.readString(
                            Path.of(
                                    "src/main/java/com/aaa/collector/stock/daily/"
                                            + "DomesticDailyOhlcvScheduler.java"));

            assertThat(source)
                    .doesNotContain("ShortSaleDomesticCorrectionScheduler")
                    .doesNotContain("T0rCorrectionStatusRepository");
        }
    }
}
