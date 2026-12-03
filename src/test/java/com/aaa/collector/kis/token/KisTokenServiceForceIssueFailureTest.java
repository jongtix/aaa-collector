package com.aaa.collector.kis.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.aaa.collector.common.retry.Sleeper;
import com.aaa.collector.common.safemode.SafeModeManager;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

/**
 * 강제 발급({@link KisTokenService#forceIssueOne}) 실패 처리 테스트 — 정책 B와 기존 무(無)안전모드 경로.
 *
 * <p>SPEC-COLLECTOR-TOKEN-002 REQ-TOKEN2-010~012 / AC-TOKEN2-012~014.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("KisTokenService 강제 발급 실패 처리 (정책 B)")
class KisTokenServiceForceIssueFailureTest {

    /** 테스트 기준 시각: 2026-03-18 09:00:00 KST */
    private static final Clock FIXED_CLOCK =
            Clock.fixed(
                    LocalDateTime.of(2026, 3, 18, 9, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant(),
                    ZoneId.of("Asia/Seoul"));

    private static final KisAccountCredential TEST_ACCOUNT =
            new KisAccountCredential("test", "12345678", "test-app-key", "test-app-secret");
    private static final KisAccountCredential STOCK_ACCOUNT =
            new KisAccountCredential("stock", "87654321", "stock-app-key", "stock-app-secret");

    @Mock private KisTokenClient kisTokenClient;

    @Mock private KisTokenRepository kisTokenRepository;

    @Mock private SafeModeManager safeModeManager;

    private Logger serviceLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void attachLogAppender() {
        serviceLogger = (Logger) LoggerFactory.getLogger(KisTokenService.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        serviceLogger.addAppender(logAppender);
    }

    @AfterEach
    void detachLogAppender() {
        serviceLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    @Nested
    @DisplayName("캐시가 남은 계좌의 강제 발급이 재시도를 소진하면 (AC-TOKEN2-012)")
    class ExhaustedWithCachedToken {

        @BeforeEach
        void runBatchWithOneAccountFailing() {
            // Arrange: test 계좌는 캐시가 있고 3회 모두 실패, stock 계좌는 캐시 없이 성공
            when(kisTokenRepository.findToken("test")).thenReturn(Optional.of("cached-test"));
            when(kisTokenRepository.findToken("stock")).thenReturn(Optional.empty());
            when(kisTokenClient.requestToken(TEST_ACCOUNT))
                    .thenThrow(new RuntimeException("KIS 5xx"));
            when(kisTokenClient.requestToken(STOCK_ACCOUNT))
                    .thenReturn(tokenResponse("forced-stock"));
            when(safeModeManager.isActive("stock")).thenReturn(false);

            // Act
            serviceFor(
                            List.of(TEST_ACCOUNT, STOCK_ACCOUNT),
                            millis -> {},
                            key -> new ReentrantLock())
                    .issueAllTokens();
        }

        @Test
        @DisplayName("재시도 3회 후 캐시를 저장·삭제하지 않고 안전 모드에도 들어가지 않는다")
        void keepsCacheWithoutSafeMode() {
            verify(kisTokenClient, times(3)).requestToken(TEST_ACCOUNT);
            verify(safeModeManager, never()).enter(eq("test"), any());
            verify(kisTokenRepository, never()).saveToken(eq("test"), any(), any());
            verify(kisTokenRepository, never()).deleteToken(any());
        }

        @Test
        @DisplayName("'기존 캐시 토큰 유지' 경고는 1건이고, 일괄 작업에는 성공이 아닌 실패로 기록한다")
        void logsKeepCacheOnceAndRecordsFailure() {
            assertThat(allMessagesContaining("기존 캐시 토큰 유지")).hasSize(1);
            assertThat(messagesContaining(Level.WARN, "[test] 토큰 강제 발급 실패 — 기존 캐시 토큰 유지"))
                    .hasSize(1);
            assertThat(allMessagesContaining("[test] 토큰 강제 발급 완료")).isEmpty();
            assertThat(allMessagesContaining("[test] access_token 강제 발급 성공")).isEmpty();
            assertThat(allMessagesContaining("[test] access_token 강제 발급 실패")).hasSize(1);
        }

        @Test
        @DisplayName("다른 계좌는 영향 없이 강제 발급·저장되고 성공으로 기록한다")
        void otherAccountIssuedNormally() {
            verify(kisTokenRepository, times(1)).saveToken(eq("stock"), eq("forced-stock"), any());
            assertThat(allMessagesContaining("[stock] access_token 강제 발급 성공")).hasSize(1);
        }
    }

    @Test
    @DisplayName("캐시가 없는 계좌의 강제 발급이 재시도를 소진하면 기존처럼 안전 모드에 들어가고 실패로 기록한다 (AC-TOKEN2-013)")
    void exhaustedWithoutCachedToken_entersSafeMode() {
        // Arrange
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.empty());
        when(kisTokenClient.requestToken(TEST_ACCOUNT)).thenThrow(new RuntimeException("KIS 5xx"));

        // Act
        defaultService().issueAllTokens();

        // Assert
        verify(safeModeManager, times(1)).enter(eq("test"), any());
        verify(kisTokenRepository, never()).deleteToken(any());
        assertThat(allMessagesContaining("기존 캐시 토큰 유지")).isEmpty();
        assertThat(allMessagesContaining("[test] access_token 강제 발급 실패")).hasSize(1);
    }

    @Test
    @DisplayName("정책 B 판정은 실패 확정 시점의 캐시 유무로 한다 — 재시도 도중 캐시가 만료되면 안전 모드에 들어간다")
    void cacheExpiredDuringRetries_entersSafeMode() {
        // Arrange: 강제 발급 시작 시점엔 캐시가 있었으나 실패 확정 시점의 재조회에선 비어 있음
        when(kisTokenRepository.findToken("test"))
                .thenReturn(Optional.of("cached-test"), Optional.empty());
        when(kisTokenClient.requestToken(TEST_ACCOUNT)).thenThrow(new RuntimeException("KIS 5xx"));

        // Act
        defaultService().issueAllTokens();

        // Assert
        verify(kisTokenRepository, times(2)).findToken("test");
        verify(safeModeManager, times(1)).enter(eq("test"), any());
        assertThat(allMessagesContaining("기존 캐시 토큰 유지")).isEmpty();
    }

    @ParameterizedTest(name = "[{index}] {1}")
    @MethodSource("invalidTokenResponses")
    @DisplayName("응답 검증 실패는 재시도 없이 전파되고 안전 모드·캐시 삭제·캐시 덮어쓰기가 없다 (AC-TOKEN2-014 a)")
    void invalidResponse_noRetryNoSafeModeNoCacheChange(
            KisTokenResponse invalidResponse, String caseName) {
        // Arrange
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of("cached-token"));
        when(kisTokenClient.requestToken(TEST_ACCOUNT)).thenReturn(invalidResponse);

        // Act & Assert
        assertThatThrownBy(() -> defaultService().forceIssueOne(TEST_ACCOUNT))
                .as(caseName)
                .isInstanceOf(KisApiResponseException.class);
        verify(kisTokenClient, times(1)).requestToken(TEST_ACCOUNT);
        verify(safeModeManager, never()).enter(any(), any());
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
        verify(kisTokenRepository, never()).deleteToken(any());
    }

    static Stream<Arguments> invalidTokenResponses() {
        return Stream.of(
                Arguments.of(null, "응답 null"),
                Arguments.of(
                        new KisTokenResponse("", "Bearer", 86_400, "2026-03-19 09:00:00"), "빈 토큰"),
                Arguments.of(
                        new KisTokenResponse("some-token", "Bearer", 86_400, "not-a-date"),
                        "파싱 불가 만료시각"));
    }

    @Test
    @DisplayName("잠금 대기 초과는 KIS 호출 없이 실패하고 안전 모드·캐시 변경이 없다 (AC-TOKEN2-014 b)")
    void lockTimeout_noSafeModeNoCacheChange() throws InterruptedException {
        // Arrange
        Lock timeoutLock = mock(Lock.class);
        when(timeoutLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(false);
        KisTokenService service =
                serviceFor(List.of(TEST_ACCOUNT), millis -> {}, key -> timeoutLock);

        // Act & Assert
        assertThatThrownBy(() -> service.forceIssueOne(TEST_ACCOUNT))
                .isInstanceOf(KisTokenIssueException.class);
        verify(kisTokenClient, never()).requestToken(any());
        verify(safeModeManager, never()).enter(any(), any());
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
        verify(kisTokenRepository, never()).deleteToken(any());
    }

    @Test
    @DisplayName("재시도 대기 중 인터럽트는 KisTokenIssueException으로 실패하고 인터럽트 플래그를 복원한다 (AC-TOKEN2-014 c)")
    void interruptedDuringBackoff_failsAndRestoresInterruptFlag() {
        InterruptOutcome outcome = forceIssueWithInterruptingSleeper();

        assertThat(outcome.thrown()).isInstanceOf(KisTokenIssueException.class);
        assertThat(outcome.interruptRestored()).isTrue();
    }

    @Test
    @DisplayName("재시도 대기 중 인터럽트는 재시도·안전 모드·캐시 변경이 없다 (AC-TOKEN2-014 c)")
    void interruptedDuringBackoff_noRetryNoSafeModeNoCacheChange() {
        forceIssueWithInterruptingSleeper();

        verify(kisTokenClient, times(1)).requestToken(TEST_ACCOUNT);
        verify(safeModeManager, never()).enter(any(), any());
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
        verify(kisTokenRepository, never()).deleteToken(any());
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    /** 인터럽트 시나리오 실행 결과. 호출 스레드에서 확인한 인터럽트 플래그를 함께 담는다. */
    private record InterruptOutcome(Throwable thrown, boolean interruptRestored) {}

    private InterruptOutcome forceIssueWithInterruptingSleeper() {
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of("cached-token"));
        when(kisTokenClient.requestToken(TEST_ACCOUNT))
                .thenThrow(new RuntimeException("first attempt fails"));
        KisTokenService service =
                serviceFor(
                        List.of(TEST_ACCOUNT),
                        millis -> {
                            throw new InterruptedException("테스트용 인터럽트");
                        },
                        key -> new ReentrantLock());

        Throwable thrown = catchThrowable(() -> service.forceIssueOne(TEST_ACCOUNT));
        // 확인과 동시에 플래그를 지워 다른 테스트로 새지 않게 한다
        return new InterruptOutcome(thrown, Thread.interrupted());
    }

    private KisTokenService defaultService() {
        return serviceFor(List.of(TEST_ACCOUNT), millis -> {}, key -> new ReentrantLock());
    }

    private KisTokenService serviceFor(
            List<KisAccountCredential> accounts, Sleeper sleeper, LockFactory lockFactory) {
        KisProperties properties =
                new KisProperties(
                        "https://localhost",
                        "testUser",
                        accounts,
                        new KisProperties.RateLimit(20, 20, 10));
        return new KisTokenService(
                properties,
                kisTokenClient,
                kisTokenRepository,
                safeModeManager,
                sleeper,
                FIXED_CLOCK,
                lockFactory);
    }

    private List<String> allMessagesContaining(String fragment) {
        return logAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(fragment))
                .toList();
    }

    private List<String> messagesContaining(Level level, String fragment) {
        return logAppender.list.stream()
                .filter(event -> level.equals(event.getLevel()))
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(fragment))
                .toList();
    }

    private static KisTokenResponse tokenResponse(String token) {
        return new KisTokenResponse(token, "Bearer", 86_400, "2026-03-19 09:00:00");
    }
}
