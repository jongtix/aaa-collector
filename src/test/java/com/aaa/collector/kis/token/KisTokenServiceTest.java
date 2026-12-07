package com.aaa.collector.kis.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.aaa.collector.common.safemode.SafeModeManager;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

@ExtendWith(MockitoExtension.class)
class KisTokenServiceTest {

    private static final DateTimeFormatter TOKEN_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 테스트 기준 시각: 2026-03-18 09:00:00 KST */
    private static final Clock FIXED_CLOCK =
            Clock.fixed(
                    LocalDateTime.of(2026, 3, 18, 9, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant(),
                    ZoneId.of("Asia/Seoul"));

    @Mock private KisTokenClient kisTokenClient;

    @Mock private KisTokenRepository kisTokenRepository;

    @Mock private SafeModeManager safeModeManager;

    private KisAccountCredential credential;
    private KisProperties kisProperties;
    private KisTokenService kisTokenService;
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

    @BeforeEach
    void setUp() {
        credential =
                new KisAccountCredential("test", "12345678", "test-app-key", "test-app-secret");
        kisProperties =
                new KisProperties(
                        "https://localhost",
                        "testUser",
                        List.of(credential),
                        new KisProperties.RateLimit(20, 20, 10));
        kisTokenService =
                new KisTokenService(
                        kisProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> new ReentrantLock());
    }

    // ── issueOne ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("issueOne 성공 — KisTokenClient 호출, KisTokenRepository.saveToken 호출, 토큰 반환")
    void issueOne_success_callsClientAndSavesTokenAndReturnsToken() {
        // Arrange
        String expectedToken = "access-token-value";
        KisTokenResponse response =
                tokenResponse(expectedToken, LocalDateTime.of(2026, 3, 19, 9, 0));
        when(kisTokenClient.requestToken(credential)).thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(false);

        // Act
        String token = kisTokenService.issueOne(credential);

        // Assert
        assertThat(token).isEqualTo(expectedToken);
        verify(kisTokenClient).requestToken(credential);
        verify(kisTokenRepository).saveToken(eq("test"), eq(expectedToken), any());
    }

    @Test
    @DisplayName("issueOne 1회 실패 후 2회차 성공 — 재시도 동작 확인")
    void issueOne_firstAttemptFails_secondAttemptSucceeds() {
        // Arrange
        String expectedToken = "retry-token-value";
        KisTokenResponse response =
                tokenResponse(expectedToken, LocalDateTime.of(2026, 3, 19, 9, 0));
        when(kisTokenClient.requestToken(credential))
                .thenThrow(new RuntimeException("network error"))
                .thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(false);

        // Act
        String token = kisTokenService.issueOne(credential);

        // Assert
        assertThat(token).isEqualTo(expectedToken);
        verify(kisTokenClient, times(2)).requestToken(credential);
        verify(kisTokenRepository).saveToken(eq("test"), eq(expectedToken), any());
    }

    @Test
    @DisplayName(
            "issueOne MAX_ATTEMPTS(3회) 모두 실패 — SafeModeManager.enter 호출, KisTokenIssueException 발생")
    void issueOne_allAttemptsFail_entersSafeModeAndThrowsException() {
        // Arrange
        RuntimeException cause = new RuntimeException("persistent error");
        when(kisTokenClient.requestToken(credential)).thenThrow(cause);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisTokenIssueException.class)
                .hasMessageContaining("test");

        verify(kisTokenClient, times(3)).requestToken(credential);
        verify(safeModeManager).enter(eq("test"), any());
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName(
            "issueOne MAX_ATTEMPTS(3회) 모두 실패 — Sleeper가 정확히 2회 호출됨 (attempt 0, 1 이후만, 마지막 시도 후 미호출)")
    void issueOne_allAttemptsFail_sleeperCalledExactlyTwice() {
        // Arrange
        AtomicInteger sleeperCallCount = new AtomicInteger(0);
        KisTokenService serviceWithCountingSleeper =
                new KisTokenService(
                        kisProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> sleeperCallCount.incrementAndGet(),
                        FIXED_CLOCK,
                        key -> new ReentrantLock());

        when(kisTokenClient.requestToken(credential))
                .thenThrow(new RuntimeException("persistent error"));

        // Act
        assertThatThrownBy(() -> serviceWithCountingSleeper.issueOne(credential))
                .isInstanceOf(KisTokenIssueException.class);

        // Assert
        assertThat(sleeperCallCount.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("AC-9.3: issueOne 재시도 백오프 — baseDelay=1000ms (delay(0)=1000ms, delay(1)=2000ms)")
    void issueOne_backoffDelays_baseDelay1000ms() throws InterruptedException {
        // Arrange
        List<Long> capturedDelays = new ArrayList<>();
        KisTokenService serviceWithCapturingSleeper =
                new KisTokenService(
                        kisProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        capturedDelays::add,
                        FIXED_CLOCK,
                        key -> new ReentrantLock());

        when(kisTokenClient.requestToken(credential))
                .thenThrow(new RuntimeException("persistent error"));

        // Act
        assertThatThrownBy(() -> serviceWithCapturingSleeper.issueOne(credential))
                .isInstanceOf(KisTokenIssueException.class);

        // Assert: delay(0,1000)=1000ms, delay(1,1000)=2000ms
        assertThat(capturedDelays).hasSize(2);
        assertThat(capturedDelays.getFirst()).isEqualTo(1000L);
        assertThat(capturedDelays.get(1)).isEqualTo(2000L);
    }

    @Test
    @DisplayName("issueOne 성공 시 안전 모드가 활성 상태였으면 SafeModeManager.exit 호출")
    void issueOne_successWhenSafeModeActive_callsSafeModeExit() {
        // Arrange
        String expectedToken = "safe-mode-exit-token";
        KisTokenResponse response =
                tokenResponse(expectedToken, LocalDateTime.of(2026, 3, 19, 9, 0));
        when(kisTokenClient.requestToken(credential)).thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(true);

        // Act
        kisTokenService.issueOne(credential);

        // Assert
        verify(safeModeManager).exit("test");
    }

    // ── T-005 (D-F): 백오프 리셋 게이트 분리 ─────────────────────────────────

    @Test
    @DisplayName(
            "issueOne 성공 시 안전 모드 활성 여부와 무관하게 resetBackoff가 무조건 호출된다" + "(REQ-SAFEMODE-005, D-F)")
    void issueOne_successRegardlessOfSafeModeActive_callsResetBackoffUnconditionally() {
        // Arrange
        String expectedToken = "reset-backoff-token";
        KisTokenResponse response =
                tokenResponse(expectedToken, LocalDateTime.of(2026, 3, 19, 9, 0));
        when(kisTokenClient.requestToken(credential)).thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(true);

        // Act
        kisTokenService.issueOne(credential);

        // Assert
        verify(safeModeManager).resetBackoff("test");
        verify(safeModeManager).exit("test");
    }

    @Test
    @DisplayName(
            "issueOne 성공 시 안전 모드가 이미 비활성(TTL 자연만료 후 성공 경로)이어도 resetBackoff는 호출되고 exit은 호출되지"
                    + " 않는다(REQ-SAFEMODE-005 핵심 시나리오, D-F)")
    void issueOne_successWhenSafeModeAlreadyInactive_callsResetBackoffButNotExit() {
        // Arrange: TTL 자연만료로 이미 isActive=false인 키가 발급에 성공하는 가장 흔한 회복 경로
        String expectedToken = "stale-backoff-reset-token";
        KisTokenResponse response =
                tokenResponse(expectedToken, LocalDateTime.of(2026, 3, 19, 9, 0));
        when(kisTokenClient.requestToken(credential)).thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(false);

        // Act
        kisTokenService.issueOne(credential);

        // Assert: exit()이 호출되지 않는 경로에서도 resetBackoff는 호출되어야 한다
        verify(safeModeManager).resetBackoff("test");
        verify(safeModeManager, never()).exit("test");
    }

    @Test
    @DisplayName("issueOne MAX_ATTEMPTS 모두 실패 시 resetBackoff는 호출되지 않는다(발급 실패는 회복 신호가 아님)")
    void issueOne_allAttemptsFail_doesNotCallResetBackoff() {
        // Arrange
        when(kisTokenClient.requestToken(credential))
                .thenThrow(new RuntimeException("persistent error"));

        // Act
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisTokenIssueException.class);

        // Assert
        verify(safeModeManager, never()).resetBackoff(any());
    }

    @Test
    @DisplayName("issueOne — 응답 만료시각이 마진(5분)과 같으면(계산값 0) 기본 TTL 1시간으로 저장된다 (AC-TOKEN2-011 b)")
    void issueOne_nearExpiryResponse_savesWithFallbackTtl() {
        // Arrange: 기준시각(09:00) + 5분 = 09:05 → 계산값 = 5분 - EXPIRY_SAFETY_MARGIN(5분) = 0
        String expectedToken = "near-expiry-token";
        LocalDateTime nearExpiry = LocalDateTime.of(2026, 3, 18, 9, 5);
        KisTokenResponse response = tokenResponse(expectedToken, nearExpiry);
        when(kisTokenClient.requestToken(credential)).thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(false);

        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);

        // Act
        kisTokenService.issueOne(credential);

        // Assert
        verify(kisTokenRepository).saveToken(eq("test"), eq(expectedToken), ttlCaptor.capture());
        assertThat(ttlCaptor.getValue()).isEqualTo(Duration.ofHours(1));
    }

    @Test
    @DisplayName("issueOne — 응답 만료시각이 마진(5분) 안쪽이면(계산값 음수) 기본 TTL 1시간으로 저장된다 (AC-TOKEN2-011 c)")
    void issueOne_insideMarginResponse_savesWithFallbackTtl() {
        // Arrange: 기준시각(09:00) + 4분 = 09:04 → 계산값 = 4분 - 5분 = -1분
        String expectedToken = "inside-margin-token";
        KisTokenResponse response =
                tokenResponse(expectedToken, LocalDateTime.of(2026, 3, 18, 9, 4));
        when(kisTokenClient.requestToken(credential)).thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(false);

        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);

        // Act
        kisTokenService.issueOne(credential);

        // Assert
        verify(kisTokenRepository).saveToken(eq("test"), eq(expectedToken), ttlCaptor.capture());
        assertThat(ttlCaptor.getValue()).isEqualTo(Duration.ofHours(1));
    }

    @Test
    @DisplayName(
            "issueOne 성공 시 정상 만료시각에서 TTL이 올바르게 계산된다 — TTL = expiredAt - now - 5분 (AC-TOKEN2-011 a)")
    void issueOne_normalExpiry_savesWithCalculatedTtl() {
        // Arrange: 만료시각 = 기준시각(09:00) + 24h = 2026-03-19 09:00 → TTL = 24h - 5min = 23h 55min
        String expectedToken = "normal-expiry-token";
        LocalDateTime expiredAt = LocalDateTime.of(2026, 3, 19, 9, 0);
        KisTokenResponse response = tokenResponse(expectedToken, expiredAt);
        when(kisTokenClient.requestToken(credential)).thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(false);

        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);

        // Act
        kisTokenService.issueOne(credential);

        // Assert
        verify(kisTokenRepository).saveToken(eq("test"), eq(expectedToken), ttlCaptor.capture());
        assertThat(ttlCaptor.getValue()).isEqualTo(Duration.ofHours(23).plusMinutes(55));
    }

    @Test
    @DisplayName("issueOne — 락 획득 후 DCL 재확인 캐시 히트 시 API 호출 없이 캐시 토큰 즉시 반환 (CR-01)")
    void issueOne_doubleCheckedLockingCacheHit_returnsCachedTokenWithoutCallingClient() {
        // Arrange
        // DCL 경로: issueOne이 락을 획득한 직후 kisTokenRepository.findToken을 재확인한다.
        // 선행 스레드가 이미 토큰을 저장한 상황을 재현하기 위해, findToken이 바로 토큰을 반환하도록 stubbing한다.
        // issueOne 내부에서 락 획득 후 호출하는 findToken(alias)이 present를 반환하면
        // kisTokenClient.requestToken은 절대 호출되지 않아야 한다.
        String cachedToken = "dck-cached-token";
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of(cachedToken));

        // Act
        String token = kisTokenService.issueOne(credential);

        // Assert
        assertThat(token).isEqualTo(cachedToken);
        verify(kisTokenClient, never()).requestToken(any());
    }

    @Test
    @DisplayName(
            "issueOne tryLock 타임아웃 — tryLock이 false 반환 시 KisTokenIssueException 발생, kisTokenClient 호출 안 함")
    void issueOne_tryLockTimeout_throwsKisTokenIssueExceptionWithoutCallingClient()
            throws InterruptedException {
        // Arrange
        // tryLock이 즉시 false를 반환하는 mock Lock을 주입한다.
        // 실제 60초 대기 없이 타임아웃 경로를 검증할 수 있다.
        Lock timeoutLock = mock(Lock.class);
        when(timeoutLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(false);

        KisTokenService serviceWithTimeoutLock =
                new KisTokenService(
                        kisProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> timeoutLock);

        // Act & Assert
        assertThatThrownBy(() -> serviceWithTimeoutLock.issueOne(credential))
                .isInstanceOf(KisTokenIssueException.class)
                .hasMessageContaining("test");

        // Assert
        verify(kisTokenClient, never()).requestToken(any());
    }

    @Test
    @DisplayName("issueOne tryLock 대기 중 인터럽트 수신 — 인터럽트 플래그 복원 후 KisTokenIssueException 발생")
    void issueOne_interruptedWhileWaitingForLock_restoresInterruptFlagAndThrowsException()
            throws InterruptedException {
        // Arrange
        // tryLock 호출 시 InterruptedException을 던지는 mock Lock을 주입한다.
        // CountDownLatch + Thread 조합 없이 인터럽트 경로를 단순하게 검증한다.
        Lock interruptibleLock = mock(Lock.class);
        when(interruptibleLock.tryLock(anyLong(), any(TimeUnit.class)))
                .thenThrow(new InterruptedException("테스트용 인터럽트"));

        KisTokenService serviceWithInterruptibleLock =
                new KisTokenService(
                        kisProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> interruptibleLock);

        AtomicBoolean interruptRestored = new AtomicBoolean(false);

        // Act
        Thread testThread =
                Thread.ofVirtual()
                        .start(
                                () ->
                                        issueAndCaptureInterruptFlag(
                                                serviceWithInterruptibleLock, interruptRestored));
        testThread.join(5000);

        // Assert
        assertThat(interruptRestored.get()).isTrue();
        verify(kisTokenClient, never()).requestToken(any());
    }

    @Test
    @DisplayName("issueOne — KisApiResponseException 발생 시 재시도 없이 즉시 전파 (CR-02)")
    void issueOne_kisApiResponseException_propagatesImmediatelyWithoutRetry() {
        // Arrange
        KisApiResponseException cause = new KisApiResponseException("test", "accessToken이 null");
        when(kisTokenClient.requestToken(credential)).thenThrow(cause);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisApiResponseException.class);

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(safeModeManager, never()).enter(any(), any());
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName("requestAndSaveToken — 응답이 null이면 KisApiResponseException 발생")
    void requestAndSaveToken_nullResponse_throwsKisApiResponseException() {
        // Arrange
        when(kisTokenClient.requestToken(credential)).thenReturn(null);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisApiResponseException.class);

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName("requestAndSaveToken — accessToken이 null이면 KisApiResponseException 발생")
    void requestAndSaveToken_nullAccessToken_throwsKisApiResponseException() {
        // Arrange: accessToken=null, accessTokenTokenExpired은 정상
        KisTokenResponse response =
                new KisTokenResponse(
                        null,
                        "Bearer",
                        86_400,
                        LocalDateTime.of(2026, 3, 19, 9, 0).format(TOKEN_TIME_FORMATTER));
        when(kisTokenClient.requestToken(credential)).thenReturn(response);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisApiResponseException.class);

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName("requestAndSaveToken — accessTokenTokenExpired가 null이면 KisApiResponseException 발생")
    void requestAndSaveToken_nullExpiredAt_throwsKisApiResponseException() {
        // Arrange: accessToken=정상, accessTokenTokenExpired=null
        KisTokenResponse response = new KisTokenResponse("valid-token", "Bearer", 86_400, null);
        when(kisTokenClient.requestToken(credential)).thenReturn(response);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisApiResponseException.class);

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName("requestAndSaveToken — accessToken이 빈 문자열이면 KisApiResponseException 발생")
    void requestAndSaveToken_blankAccessToken_throwsKisApiResponseException() {
        // Arrange: accessToken="", accessTokenTokenExpired는 정상
        KisTokenResponse response =
                new KisTokenResponse(
                        "",
                        "Bearer",
                        86_400,
                        LocalDateTime.of(2026, 3, 19, 9, 0).format(TOKEN_TIME_FORMATTER));
        when(kisTokenClient.requestToken(credential)).thenReturn(response);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisApiResponseException.class);

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName("requestAndSaveToken — accessToken이 공백 문자열이면 KisApiResponseException 발생")
    void requestAndSaveToken_whitespaceAccessToken_throwsKisApiResponseException() {
        // Arrange: accessToken="   ", accessTokenTokenExpired는 정상
        KisTokenResponse response =
                new KisTokenResponse(
                        "   ",
                        "Bearer",
                        86_400,
                        LocalDateTime.of(2026, 3, 19, 9, 0).format(TOKEN_TIME_FORMATTER));
        when(kisTokenClient.requestToken(credential)).thenReturn(response);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisApiResponseException.class);

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName(
            "requestAndSaveToken — accessTokenTokenExpired가 빈 문자열이면 KisApiResponseException 발생")
    void requestAndSaveToken_blankExpiredAt_throwsKisApiResponseException() {
        // Arrange: accessToken=정상, accessTokenTokenExpired=""
        KisTokenResponse response = new KisTokenResponse("valid-token", "Bearer", 86_400, "");
        when(kisTokenClient.requestToken(credential)).thenReturn(response);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisApiResponseException.class);

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName(
            "requestAndSaveToken — accessTokenTokenExpired가 잘못된 형식이면 KisApiResponseException 발생")
    void requestAndSaveToken_malformedExpiredAt_throwsKisApiResponseException() {
        // Arrange: accessToken=정상, accessTokenTokenExpired="2026/03/19" (yyyy/MM/dd 형식은 파싱 불가)
        KisTokenResponse response =
                new KisTokenResponse("valid-token", "Bearer", 86_400, "2026/03/19");
        when(kisTokenClient.requestToken(credential)).thenReturn(response);

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.issueOne(credential))
                .isInstanceOf(KisApiResponseException.class)
                .cause()
                .isInstanceOf(DateTimeParseException.class);

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(kisTokenRepository, never()).saveToken(any(), any(), any());
    }

    @Test
    @DisplayName("sleepBeforeRetry — sleep 중 인터럽트 수신 시 인터럽트 플래그 복원 후 KisTokenIssueException 발생")
    void sleepBeforeRetry_interruptedDuringSleep_restoresInterruptFlagAndThrowsException()
            throws InterruptedException {
        // Arrange
        // sleeper가 InterruptedException을 던지는 KisTokenService 인스턴스 생성
        KisTokenService serviceWithInterruptibleSleeper = serviceWithInterruptingSleeper();

        // 첫 번째 시도 실패 → sleepBeforeRetry 호출 → InterruptedException 발생 경로
        when(kisTokenClient.requestToken(credential))
                .thenThrow(new RuntimeException("first attempt fails"));

        AtomicBoolean interruptRestored = new AtomicBoolean(false);

        // Act
        Thread testThread =
                Thread.ofVirtual()
                        .start(
                                () ->
                                        issueAndCaptureInterruptFlag(
                                                serviceWithInterruptibleSleeper,
                                                interruptRestored));

        testThread.join(5000);

        // Assert
        assertThat(interruptRestored.get()).isTrue();
    }

    // ── getValidToken ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("getValidToken 캐시 히트 — Repository에서 토큰 반환, KisTokenClient 호출 안 함")
    void getValidToken_cacheHit_returnsTokenWithoutCallingClient() {
        // Arrange
        String cachedToken = "cached-token";
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of(cachedToken));

        // Act
        String token = kisTokenService.getValidToken("test");

        // Assert
        assertThat(token).isEqualTo(cachedToken);
        verify(kisTokenClient, never()).requestToken(any());
    }

    @Test
    @DisplayName("getValidToken 캐시 미스 — issueOne 호출되어 새 토큰 발급")
    void getValidToken_cacheMiss_issuesNewToken() {
        // Arrange
        String newToken = "newly-issued-token";
        KisTokenResponse response = tokenResponse(newToken, LocalDateTime.of(2026, 3, 19, 9, 0));
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.empty());
        when(kisTokenClient.requestToken(credential)).thenReturn(response);
        when(safeModeManager.isActive("test")).thenReturn(false);

        // Act
        String token = kisTokenService.getValidToken("test");

        // Assert
        assertThat(token).isEqualTo(newToken);
        verify(kisTokenClient).requestToken(credential);
        verify(kisTokenRepository).saveToken(eq("test"), eq(newToken), any());
    }

    @Test
    @DisplayName("getValidToken 미등록 alias — IllegalArgumentException 발생")
    void getValidToken_unknownAlias_throwsIllegalArgumentException() {
        // Arrange
        when(kisTokenRepository.findToken("unknown")).thenReturn(Optional.empty());

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.getValidToken("unknown"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown");

        verify(kisTokenClient, never()).requestToken(any());
    }

    // ── issueAllApprovalKeys ──────────────────────────────────────────────────

    @Test
    @DisplayName("issueAllApprovalKeys — 전 계좌에 대해 requestApprovalKey가 계좌 수만큼 호출된다")
    void issueAllApprovalKeys_callsRequestApprovalKeyForEachAccount() {
        // Arrange
        KisAccountCredential secondCredential =
                new KisAccountCredential("stock", "87654321", "stock-app-key", "stock-app-secret");
        KisProperties multiAccountProperties =
                new KisProperties(
                        "https://localhost",
                        "testUser",
                        List.of(credential, secondCredential),
                        new KisProperties.RateLimit(20, 20, 10));
        KisTokenService multiAccountService =
                new KisTokenService(
                        multiAccountProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> new ReentrantLock());

        when(kisTokenClient.requestApprovalKey(credential))
                .thenReturn(new KisApprovalKeyResponse("approval-key-test"));
        when(kisTokenClient.requestApprovalKey(secondCredential))
                .thenReturn(new KisApprovalKeyResponse("approval-key-stock"));

        // Act
        multiAccountService.issueAllApprovalKeys();

        // Assert
        verify(kisTokenClient, timeout(5000).times(1)).requestApprovalKey(credential);
        verify(kisTokenClient, timeout(5000).times(1)).requestApprovalKey(secondCredential);
        verify(kisTokenRepository, timeout(5000).times(1))
                .saveApprovalKey("test", "approval-key-test");
        verify(kisTokenRepository, timeout(5000).times(1))
                .saveApprovalKey("stock", "approval-key-stock");
    }

    @Test
    @DisplayName("issueAllApprovalKeys — 일부 계좌 실패 시 다른 계좌는 정상 처리되고 예외 없이 완료된다")
    void issueAllApprovalKeys_oneAccountFails_otherAccountSucceeds() {
        // Arrange
        KisAccountCredential accountB =
                new KisAccountCredential("stock", "87654321", "stock-app-key", "stock-app-secret");
        KisProperties multiAccountProperties =
                new KisProperties(
                        "https://localhost",
                        "testUser",
                        List.of(credential, accountB),
                        new KisProperties.RateLimit(20, 20, 10));
        KisTokenService multiAccountService =
                new KisTokenService(
                        multiAccountProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> new ReentrantLock());

        when(kisTokenClient.requestApprovalKey(credential))
                .thenReturn(new KisApprovalKeyResponse("approval-key-test"));
        when(kisTokenClient.requestApprovalKey(accountB))
                .thenThrow(new RuntimeException("B 승인키 발급 실패"));

        // Act: 예외 없이 완료되어야 함
        multiAccountService.issueAllApprovalKeys();

        // Assert: A는 성공적으로 저장, B는 실패 후 경고 로그 (saveApprovalKey 미호출)
        verify(kisTokenRepository, timeout(5000).times(1))
                .saveApprovalKey("test", "approval-key-test");
        verify(kisTokenRepository, timeout(5000).times(0)).saveApprovalKey(eq("stock"), any());
    }

    // ── issueAllTokens ────────────────────────────────────────────────────────

    @Test
    @DisplayName("issueAllTokens — 전 계좌에 대해 requestToken이 계좌 수만큼 호출된다 (AC-1)")
    void issueAllTokens_callsRequestTokenForEachAccount() {
        // Arrange
        KisAccountCredential secondCredential =
                new KisAccountCredential("stock", "87654321", "stock-app-key", "stock-app-secret");
        KisProperties multiAccountProperties =
                new KisProperties(
                        "https://localhost",
                        "testUser",
                        List.of(credential, secondCredential),
                        new KisProperties.RateLimit(20, 20, 10));
        KisTokenService multiAccountService =
                new KisTokenService(
                        multiAccountProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> new ReentrantLock());

        when(kisTokenRepository.findToken(any())).thenReturn(Optional.empty());
        when(kisTokenClient.requestToken(credential))
                .thenReturn(tokenResponse("token-test", LocalDateTime.of(2026, 3, 19, 9, 0)));
        when(kisTokenClient.requestToken(secondCredential))
                .thenReturn(tokenResponse("token-stock", LocalDateTime.of(2026, 3, 19, 9, 0)));
        when(safeModeManager.isActive(any())).thenReturn(false);

        // Act
        multiAccountService.issueAllTokens();

        // Assert
        verify(kisTokenClient, timeout(5000).times(1)).requestToken(credential);
        verify(kisTokenClient, timeout(5000).times(1)).requestToken(secondCredential);
        verify(kisTokenRepository, timeout(5000)).saveToken(eq("test"), eq("token-test"), any());
        verify(kisTokenRepository, timeout(5000)).saveToken(eq("stock"), eq("token-stock"), any());
    }

    @Test
    @DisplayName("issueAllTokens — 일부 계좌 발급 실패 시 다른 계좌는 정상 처리되고 예외 없이 완료된다 (AC-2)")
    void issueAllTokens_oneAccountFails_otherAccountSucceedsWithoutException() {
        // Arrange
        KisAccountCredential failingCredential =
                new KisAccountCredential("stock", "87654321", "stock-app-key", "stock-app-secret");
        KisProperties multiAccountProperties =
                new KisProperties(
                        "https://localhost",
                        "testUser",
                        List.of(credential, failingCredential),
                        new KisProperties.RateLimit(20, 20, 10));
        KisTokenService multiAccountService =
                new KisTokenService(
                        multiAccountProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> new ReentrantLock());

        when(kisTokenRepository.findToken(any())).thenReturn(Optional.empty());
        when(kisTokenClient.requestToken(credential))
                .thenReturn(tokenResponse("token-test", LocalDateTime.of(2026, 3, 19, 9, 0)));
        when(kisTokenClient.requestToken(failingCredential))
                .thenThrow(new RuntimeException("persistent error"));

        // Act: 예외 없이 완료되어야 함 (부분 실패 허용)
        multiAccountService.issueAllTokens();

        // Assert: test 계좌는 성공 저장, stock 계좌는 재시도 소진 후 SafeMode 기록
        verify(kisTokenRepository, timeout(5000)).saveToken(eq("test"), eq("token-test"), any());
        verify(kisTokenRepository, timeout(5000).times(0)).saveToken(eq("stock"), any(), any());
        verify(safeModeManager, timeout(5000)).enter(eq("stock"), any());
    }

    @Test
    @DisplayName(
            "issueAllTokens — 캐시에 토큰이 있어도 계좌마다 KIS 발급을 정확히 1회 호출하고 응답 토큰을 저장한다"
                    + " (AC-TOKEN2-006)")
    void issueAllTokens_cachedToken_stillCallsKisForEachAccount() {
        // Arrange: SPEC-COLLECTOR-TOKEN-002 강제 발급 — 기존 "캐시 히트 시 호출 0회" 단정을 뒤집는다
        KisAccountCredential secondCredential =
                new KisAccountCredential("stock", "87654321", "stock-app-key", "stock-app-secret");
        KisTokenService multiAccountService = serviceFor(List.of(credential, secondCredential));

        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of("cached-test"));
        when(kisTokenRepository.findToken("stock")).thenReturn(Optional.of("cached-stock"));
        when(kisTokenClient.requestToken(credential))
                .thenReturn(tokenResponse("forced-test", LocalDateTime.of(2026, 3, 19, 9, 0)));
        when(kisTokenClient.requestToken(secondCredential))
                .thenReturn(tokenResponse("forced-stock", LocalDateTime.of(2026, 3, 19, 9, 0)));
        when(safeModeManager.isActive(any())).thenReturn(false);

        // Act
        multiAccountService.issueAllTokens();

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(kisTokenClient, times(1)).requestToken(secondCredential);
        verify(kisTokenRepository, times(1)).saveToken(eq("test"), eq("forced-test"), any());
        verify(kisTokenRepository, times(1)).saveToken(eq("stock"), eq("forced-stock"), any());
    }

    @Test
    @DisplayName(
            "issueAllTokens — 직전 캐시와 같은 토큰을 받아도 성공 처리·저장하고 비교 결과 '같음'을 남긴다" + " (AC-TOKEN2-007)")
    void issueAllTokens_sameTokenReturned_succeedsAndLogsSame() {
        // Arrange: KIS 6시간 규칙상 직전 토큰을 그대로 돌려받는 상황
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of("token-a"));
        when(kisTokenClient.requestToken(credential))
                .thenReturn(tokenResponse("token-a", LocalDateTime.of(2026, 3, 19, 9, 0)));
        when(safeModeManager.isActive("test")).thenReturn(false);

        // Act
        kisTokenService.issueAllTokens();

        // Assert
        verify(kisTokenRepository, times(1)).saveToken(eq("test"), eq("token-a"), any());
        verify(safeModeManager, never()).enter(any(), any());
        List<String> forcedLogs = messagesContaining(Level.INFO, "[test] 토큰 강제 발급 완료");
        assertThat(forcedLogs).hasSize(1);
        assertThat(forcedLogs.getFirst()).contains("직전 캐시 대비=같음").contains("만료시각=2026-03-19T09:00");
        assertThat(messagesContaining(Level.INFO, "[test] access_token 강제 발급 성공")).hasSize(1);
    }

    @Test
    @DisplayName(
            "강제 발급이 잠금을 쥔 동안 지연 발급은 잠금을 기다렸다가 재확인에서 캐시를 재사용한다 — KIS 호출 1회" + " (AC-TOKEN2-009)")
    void forcedIssueHoldingLock_lazyIssueWaitsAndReusesCache() throws InterruptedException {
        // Arrange: 저장한 값을 그대로 돌려주는 상태형 저장소 대역 + 실제 공유 잠금
        ReentrantLock sharedLock = new ReentrantLock();
        KisTokenService service =
                new KisTokenService(
                        kisProperties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> sharedLock);
        Map<String, String> store = new ConcurrentHashMap<>();
        when(kisTokenRepository.findToken("test"))
                .thenAnswer(inv -> Optional.ofNullable(store.get("test")));
        doAnswer(
                        inv -> {
                            store.put(inv.getArgument(0), inv.getArgument(1));
                            return null;
                        })
                .when(kisTokenRepository)
                .saveToken(eq("test"), any(), any());
        CountDownLatch forcedInKis = new CountDownLatch(1);
        CountDownLatch releaseKis = new CountDownLatch(1);
        when(kisTokenClient.requestToken(credential))
                .thenAnswer(
                        inv -> {
                            forcedInKis.countDown();
                            releaseKis.await();
                            return tokenResponse(
                                    "forced-token", LocalDateTime.of(2026, 3, 19, 9, 0));
                        });
        when(safeModeManager.isActive("test")).thenReturn(false);

        Thread forcedThread = new Thread(service::issueAllTokens);
        forcedThread.start();
        assertThat(forcedInKis.await(5, TimeUnit.SECONDS)).isTrue();

        AtomicReference<String> lazyResult = new AtomicReference<>();
        Thread lazyThread = new Thread(() -> lazyResult.set(service.getValidToken("test")));

        // Act: 지연 발급 스레드가 잠금 대기 상태임을 확인한 뒤에만 래치를 푼다(공허 통과 방지)
        Thread.State lazyStateBeforeRelease =
                startAndCaptureQueuedState(lazyThread, sharedLock, releaseKis);
        forcedThread.join(5000);
        lazyThread.join(5000);

        // Assert
        assertThat(lazyStateBeforeRelease).isIn(Thread.State.TIMED_WAITING, Thread.State.WAITING);
        verify(kisTokenClient, times(1)).requestToken(credential);
        assertThat(store).containsEntry("test", "forced-token");
        assertThat(lazyResult.get()).isEqualTo("forced-token");
    }

    @Test
    @DisplayName("issueAllTokens — 강제 발급 성공 시 백오프 초기화 1회, 안전 모드 해제 1회 (AC-TOKEN2-010)")
    void issueAllTokens_successWhileSafeModeActive_resetsBackoffAndExits() {
        // Arrange
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of("cached-token"));
        when(kisTokenClient.requestToken(credential))
                .thenReturn(tokenResponse("forced-token", LocalDateTime.of(2026, 3, 19, 9, 0)));
        when(safeModeManager.isActive("test")).thenReturn(true);

        // Act
        kisTokenService.issueAllTokens();

        // Assert
        verify(kisTokenClient, times(1)).requestToken(credential);
        verify(safeModeManager, times(1)).resetBackoff("test");
        verify(safeModeManager, times(1)).exit("test");
    }

    // ── getValidApprovalKey ───────────────────────────────────────────────────

    @Test
    @DisplayName("getValidApprovalKey 캐시 히트 — Repository에서 승인키 반환, KisTokenClient 호출 안 함")
    void getValidApprovalKey_cacheHit_returnsApprovalKeyWithoutCallingClient() {
        // Arrange
        String cachedKey = "cached-approval-key";
        when(kisTokenRepository.findApprovalKey("test")).thenReturn(Optional.of(cachedKey));

        // Act
        String result = kisTokenService.getValidApprovalKey("test");

        // Assert
        assertThat(result).isEqualTo(cachedKey);
        verify(kisTokenClient, never()).requestApprovalKey(any());
    }

    @Test
    @DisplayName("getValidApprovalKey 캐시 미스 — requestApprovalKey 호출 후 저장하고 반환")
    void getValidApprovalKey_cacheMiss_issuesAndSavesAndReturnsNewKey() {
        // Arrange
        String newKey = "new-approval-key";
        when(kisTokenRepository.findApprovalKey("test")).thenReturn(Optional.empty());
        when(kisTokenClient.requestApprovalKey(credential))
                .thenReturn(new KisApprovalKeyResponse(newKey));

        // Act
        String result = kisTokenService.getValidApprovalKey("test");

        // Assert
        assertThat(result).isEqualTo(newKey);
        verify(kisTokenClient).requestApprovalKey(credential);
        verify(kisTokenRepository).saveApprovalKey("test", newKey);
    }

    @Test
    @DisplayName("getValidApprovalKey 미등록 alias — IllegalArgumentException 발생")
    void getValidApprovalKey_unknownAlias_throwsIllegalArgumentException() {
        // Arrange
        when(kisTokenRepository.findApprovalKey("unknown")).thenReturn(Optional.empty());

        // Act & Assert
        assertThatThrownBy(() -> kisTokenService.getValidApprovalKey("unknown"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown");

        verify(kisTokenClient, never()).requestApprovalKey(any());
    }

    // ── invalidateApprovalKey (REQ-WSRES2-007) ──────────────────────────────────

    @Test
    @DisplayName(
            "invalidateApprovalKey — KisTokenRepository.deleteApprovalKey(alias) 위임 호출"
                    + " (REQ-WSRES2-007)")
    void invalidateApprovalKey_delegatesToRepositoryDelete() {
        // Act
        kisTokenService.invalidateApprovalKey("test");

        // Assert
        verify(kisTokenRepository).deleteApprovalKey("test");
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private KisTokenService serviceFor(List<KisAccountCredential> accounts) {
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
                millis -> {},
                FIXED_CLOCK,
                key -> new ReentrantLock());
    }

    private List<String> messagesContaining(Level level, String fragment) {
        return logAppender.list.stream()
                .filter(event -> level.equals(event.getLevel()))
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(fragment))
                .toList();
    }

    private KisTokenResponse tokenResponse(String token, LocalDateTime expiredAt) {
        return new KisTokenResponse(
                token, "Bearer", 86_400, expiredAt.format(TOKEN_TIME_FORMATTER));
    }

    /** sleep 호출 즉시 {@link InterruptedException}을 던지는 sleeper를 주입한 KisTokenService. */
    private KisTokenService serviceWithInterruptingSleeper() {
        return new KisTokenService(
                kisProperties,
                kisTokenClient,
                kisTokenRepository,
                safeModeManager,
                millis -> {
                    throw new InterruptedException("테스트용 인터럽트");
                },
                FIXED_CLOCK,
                key -> new ReentrantLock());
    }

    /**
     * {@code service.issueOne(credential)}을 호출하고, {@link KisTokenIssueException}이 전파된 시점의 현재 스레드
     * 인터럽트 플래그를 {@code interruptRestored}에 기록한다(별도 스레드에서 실행해 테스트 스레드 플래그 오염을 막는다).
     */
    private void issueAndCaptureInterruptFlag(
            KisTokenService service, AtomicBoolean interruptRestored) {
        try {
            service.issueOne(credential);
        } catch (KisTokenIssueException ex) {
            interruptRestored.set(Thread.currentThread().isInterrupted());
        }
    }

    /**
     * {@code lazyThread}를 시작해 {@code sharedLock} 대기열에 들어간 것을 확인한 뒤 그 시점의 스레드 상태를 반환한다. 대기 확인이 실패해도
     * {@code releaseKis}는 반드시 해제해 강제 발급 스레드가 영구 대기하지 않게 한다.
     */
    private static Thread.State startAndCaptureQueuedState(
            Thread lazyThread, ReentrantLock sharedLock, CountDownLatch releaseKis) {
        try {
            lazyThread.start();
            await().atMost(Duration.ofSeconds(5))
                    .until(() -> sharedLock.hasQueuedThread(lazyThread));
            return lazyThread.getState();
        } finally {
            releaseKis.countDown();
        }
    }
}
