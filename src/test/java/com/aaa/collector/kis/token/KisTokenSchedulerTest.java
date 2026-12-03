package com.aaa.collector.kis.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Method;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Scheduled;

@ExtendWith(MockitoExtension.class)
class KisTokenSchedulerTest {

    @Mock private KisTokenService kisTokenService;

    @InjectMocks private KisTokenScheduler kisTokenScheduler;

    @Test
    @DisplayName(
            "refreshTokens 호출 시 강제 발급 일괄 작업(issueAllTokens)이 approval_key 일괄 발급보다 먼저 각 1회 실행된다"
                    + " (AC-TOKEN2-001)")
    void refreshTokens_callsIssueAllTokensBeforeIssueAllApprovalKeys() {
        kisTokenScheduler.refreshTokens();

        InOrder inOrder = inOrder(kisTokenService);
        inOrder.verify(kisTokenService, times(1)).issueAllTokens();
        inOrder.verify(kisTokenService, times(1)).issueAllApprovalKeys();
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    @DisplayName(
            "refreshTokens의 @Scheduled cron은 평일 08:10 KST('0 10 8 * * MON-FRI')이고 zone은 'Asia/Seoul'이다"
                    + " (AC-TOKEN2-001)")
    void refreshTokens_hasCorrectScheduledAnnotation() throws NoSuchMethodException {
        Method method = KisTokenScheduler.class.getMethod("refreshTokens");
        Scheduled scheduled = method.getAnnotation(Scheduled.class);

        assertThat(scheduled).isNotNull();
        assertThat(scheduled.cron()).isEqualTo("0 10 8 * * MON-FRI");
        assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
    }

    // ── T-004: 주말 전용 무조건 발급 트리거 (REQ-SAFEMODE-009/010/012) ────────

    @Test
    @DisplayName(
            "refreshWeekendTokens 호출 시 issueAllTokens()만 1회 호출되고 issueAllApprovalKeys()는 호출되지 않는다"
                    + " (AC-TOKEN2-002)")
    void refreshWeekendTokens_callsOnlyIssueAllTokens() {
        kisTokenScheduler.refreshWeekendTokens();

        verify(kisTokenService, times(1)).issueAllTokens();
        verify(kisTokenService, never()).issueAllApprovalKeys();
    }

    @Test
    @DisplayName(
            "refreshWeekendTokens의 @Scheduled cron은 주말 08:10 KST('0 10 8 * * SAT,SUN')이고 zone은 'Asia/Seoul'이다"
                    + " (AC-TOKEN2-002)")
    void refreshWeekendTokens_hasCorrectScheduledAnnotation() throws NoSuchMethodException {
        Method method = KisTokenScheduler.class.getMethod("refreshWeekendTokens");
        Scheduled scheduled = method.getAnnotation(Scheduled.class);

        assertThat(scheduled).isNotNull();
        assertThat(scheduled.cron()).isEqualTo("0 10 8 * * SAT,SUN");
        assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
    }
}
