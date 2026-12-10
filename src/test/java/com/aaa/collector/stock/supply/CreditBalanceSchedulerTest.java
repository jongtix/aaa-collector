package com.aaa.collector.stock.supply;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.aaa.collector.schedule.BatchCrons;
import java.lang.reflect.Method;
import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Scheduled;

@ExtendWith(MockitoExtension.class)
@DisplayName("CreditBalanceScheduler 단위 테스트 (SPEC-COLLECTOR-AFTERMKT-001 REQ-AMK-002, AC-003(2))")
class CreditBalanceSchedulerTest {

    @Mock private DomesticSupplyDemandCollectionService supplyDemandService;

    @InjectMocks private CreditBalanceScheduler scheduler;

    @Nested
    @DisplayName("cron 어노테이션 — 신용잔고 전용 cron 상수로 독립 트리거")
    class ScheduledAnnotation {

        @Test
        @DisplayName("@Scheduled cron·zone은 신용잔고 cron 상수(평일 19:00 KST)와 같다")
        void scheduledEqualsCreditBalanceConstant() throws NoSuchMethodException {
            Method method = CreditBalanceScheduler.class.getMethod("collectCreditBalance");
            Scheduled scheduled = method.getAnnotation(Scheduled.class);

            assertThat(scheduled).isNotNull();
            assertThat(scheduled.cron()).isEqualTo(BatchCrons.DOMESTIC_CREDIT_BALANCE_CRON);
            assertThat(scheduled.cron()).isEqualTo("0 0 19 * * MON-FRI");
            assertThat(scheduled.zone()).isEqualTo(BatchCrons.DOMESTIC_CREDIT_BALANCE_ZONE);
            assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
        }

        @Test
        @DisplayName("fixedDelay/fixedRate 미사용 — cron만 사용 (ADR-008)")
        void noFixedDelayOrRate() throws NoSuchMethodException {
            Method method = CreditBalanceScheduler.class.getMethod("collectCreditBalance");
            Scheduled scheduled = method.getAnnotation(Scheduled.class);

            assertThat(scheduled.fixedDelay()).isEqualTo(-1L);
            assertThat(scheduled.fixedRate()).isEqualTo(-1L);
            assertThat(scheduled.fixedDelayString()).isEmpty();
            assertThat(scheduled.fixedRateString()).isEmpty();
        }
    }

    @Nested
    @DisplayName("collectCreditBalance — 신용잔고 단독 진입점 호출과 예외 경로")
    class Invocation {

        @Test
        @DisplayName("정상 흐름 — 신용잔고 단독 진입점만 1회 호출한다(체인 진입점 미호출)")
        void callsCreditBalanceEntryOnly() {
            scheduler.collectCreditBalance();

            verify(supplyDemandService).collectCreditBalance(any(LocalDate.class));
            verifyNoMoreInteractions(supplyDemandService);
        }

        @Test
        @DisplayName("진입점 밖 예외(개장일 판정·종목 조회 실패)는 삼키지 않고 Spring 스케줄러 오류 처리기로 넘긴다")
        void exceptionOutsideKindIsolationPropagates() {
            doThrow(new IllegalStateException("종목 조회 실패"))
                    .when(supplyDemandService)
                    .collectCreditBalance(any(LocalDate.class));

            assertThatThrownBy(scheduler::collectCreditBalance)
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
