package com.aaa.collector.kis.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.aaa.collector.common.safemode.SafeModeManager;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

/**
 * 토큰 발급 경로별 로그 구분과 비밀값 비노출 테스트.
 *
 * <p>SPEC-COLLECTOR-TOKEN-002 REQ-TOKEN2-013·014 / AC-TOKEN2-008·015. 로그 캡처는 루트 로거에 붙여 {@code
 * RetryExecutor} 등 다른 로거가 남긴 로그와 예외 메시지까지 함께 검사한다.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("KisTokenService 로그 구분·비밀값 비노출")
class KisTokenServiceLogTest {

    /** 테스트 기준 시각: 2026-03-18 09:00:00 KST */
    private static final Clock FIXED_CLOCK =
            Clock.fixed(
                    LocalDateTime.of(2026, 3, 18, 9, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant(),
                    ZoneId.of("Asia/Seoul"));

    private static final KisAccountCredential TEST_ACCOUNT =
            new KisAccountCredential("test", "12345678", "test-app-key", "test-app-secret");

    private static final String ISSUED_TOKEN = "SECRET-ISSUED-TOKEN-7f3a";
    private static final String CACHED_TOKEN = "SECRET-CACHED-TOKEN-91bc";
    private static final String APPROVAL_KEY = "SECRET-APPROVAL-KEY-c0de";

    @Mock private KisTokenClient kisTokenClient;

    @Mock private KisTokenRepository kisTokenRepository;

    @Mock private SafeModeManager safeModeManager;

    private KisTokenService service;
    private Logger rootLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        logAppender = new ListAppender<>();
        logAppender.start();
        rootLogger.addAppender(logAppender);

        KisProperties properties =
                new KisProperties(
                        "https://localhost",
                        "testUser",
                        List.of(TEST_ACCOUNT),
                        new KisProperties.RateLimit(20, 20, 10));
        service =
                new KisTokenService(
                        properties,
                        kisTokenClient,
                        kisTokenRepository,
                        safeModeManager,
                        millis -> {},
                        FIXED_CLOCK,
                        key -> new ReentrantLock());
    }

    @AfterEach
    void tearDown() {
        rootLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    // ── 경로별 로그 구분 (AC-TOKEN2-015) ─────────────────────────────────────────

    @Test
    @DisplayName("직전 캐시 없이 강제 발급 성공 — '토큰 강제 발급 완료' 로그에 비교 결과 '없음'이 남는다")
    void forcedIssue_noPreviousCache_logsNone() {
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.empty());
        when(kisTokenClient.requestToken(TEST_ACCOUNT)).thenReturn(tokenResponse(ISSUED_TOKEN));

        service.forceIssueOne(TEST_ACCOUNT);

        assertThat(infoMessagesContaining("[test] 토큰 강제 발급 완료"))
                .singleElement()
                .asString()
                .contains("직전 캐시 대비=없음");
    }

    @Test
    @DisplayName("직전 캐시와 다른 토큰으로 강제 발급 성공 — 비교 결과 '다름'이 남는다")
    void forcedIssue_differentToken_logsDifferent() {
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of(CACHED_TOKEN));
        when(kisTokenClient.requestToken(TEST_ACCOUNT)).thenReturn(tokenResponse(ISSUED_TOKEN));

        service.forceIssueOne(TEST_ACCOUNT);

        assertThat(infoMessagesContaining("[test] 토큰 강제 발급 완료"))
                .singleElement()
                .asString()
                .contains("직전 캐시 대비=다름");
    }

    @Test
    @DisplayName("지연 발급에서 KIS를 실제로 호출하면 '토큰 지연 발급 완료' 로그 1건만 남는다 (AC-TOKEN2-008 c)")
    void lazyIssue_actualIssuance_logsLazyIssued() {
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.empty());
        when(kisTokenClient.requestToken(TEST_ACCOUNT)).thenReturn(tokenResponse(ISSUED_TOKEN));

        String token = service.getValidToken("test");

        assertThat(token).isEqualTo(ISSUED_TOKEN);
        assertThat(infoMessagesContaining("[test] 토큰 지연 발급 완료 (만료시각=2026-03-19T09:00)")).hasSize(1);
        assertThat(infoMessagesContaining("토큰 강제 발급 완료")).isEmpty();
        assertThat(infoMessagesContaining("캐시 토큰 재사용")).isEmpty();
    }

    @Test
    @DisplayName("잠금 후 재확인에서 캐시를 재사용하면 KIS 미호출로 '캐시 토큰 재사용' 로그 1건만 남는다 (AC-TOKEN2-008 b)")
    void lazyIssue_recheckHit_logsCacheReuse() {
        // 잠금 전 조회는 비어 있고, 잠금 획득 후 재확인에서 다른 스레드가 저장한 토큰이 보인다
        when(kisTokenRepository.findToken("test"))
                .thenReturn(Optional.empty(), Optional.of(CACHED_TOKEN));

        String token = service.getValidToken("test");

        assertThat(token).isEqualTo(CACHED_TOKEN);
        verify(kisTokenClient, never()).requestToken(any());
        assertThat(infoMessagesContaining("[test] 잠금 후 재확인 — 캐시 토큰 재사용, KIS 미호출")).hasSize(1);
        assertThat(infoMessagesContaining("토큰 지연 발급 완료")).isEmpty();
    }

    @Test
    @DisplayName("잠금 전 캐시 적중은 기록하지 않는다 (AC-TOKEN2-008 a)")
    void lazyIssue_preLockHit_logsNothing() {
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of(CACHED_TOKEN));

        String token = service.getValidToken("test");

        assertThat(token).isEqualTo(CACHED_TOKEN);
        verify(kisTokenClient, never()).requestToken(any());
        assertThat(serviceMessages()).isEmpty();
    }

    // ── 비밀값 비노출 (AC-TOKEN2-015, REQ-TOKEN2-014) ─────────────────────────────

    @Test
    @DisplayName("성공·재사용 경로 전체에서 어떤 로그·예외 메시지에도 토큰·approval_key 문자열이 없다")
    void successPaths_neverExposeSecrets() {
        // Arrange: 강제(캐시 있음·다른 토큰) → 지연(재확인 재사용) → 승인키 일괄·강제 재발급
        when(kisTokenRepository.findToken("test"))
                .thenReturn(Optional.of(CACHED_TOKEN), Optional.empty(), Optional.of(ISSUED_TOKEN));
        when(kisTokenClient.requestToken(TEST_ACCOUNT)).thenReturn(tokenResponse(ISSUED_TOKEN));
        when(kisTokenClient.requestApprovalKey(TEST_ACCOUNT))
                .thenReturn(new KisApprovalKeyResponse(APPROVAL_KEY));

        // Act
        service.issueAllTokens();
        service.getValidToken("test");
        service.issueAllApprovalKeys();
        service.reissueApprovalKey("test");

        // Assert
        assertThat(logAppender.list).isNotEmpty();
        assertThat(allLoggedText()).noneMatch(KisTokenServiceLogTest::containsSecret);
    }

    @Test
    @DisplayName("실패 경로(정책 B 유지·응답 검증 실패)에서도 로그·예외 메시지에 토큰 문자열이 없다")
    void failurePaths_neverExposeSecrets() {
        // Arrange: 정책 B(재시도 소진 + 캐시 유지) → 응답 만료시각 파싱 실패
        when(kisTokenRepository.findToken("test")).thenReturn(Optional.of(CACHED_TOKEN));
        when(kisTokenClient.requestToken(TEST_ACCOUNT))
                .thenThrow(new RuntimeException("KIS 5xx"))
                .thenThrow(new RuntimeException("KIS 5xx"))
                .thenThrow(new RuntimeException("KIS 5xx"))
                .thenReturn(new KisTokenResponse(ISSUED_TOKEN, "Bearer", 86_400, "not-a-date"));

        // Act
        Throwable policyB = catchThrowable(() -> service.forceIssueOne(TEST_ACCOUNT));
        Throwable invalid = catchThrowable(() -> service.forceIssueOne(TEST_ACCOUNT));

        // Assert
        assertThat(List.of(policyB, invalid)).allSatisfy(t -> assertThat(t).isNotNull());
        assertThat(throwableTexts(policyB, invalid))
                .noneMatch(KisTokenServiceLogTest::containsSecret);
        assertThat(allLoggedText()).noneMatch(KisTokenServiceLogTest::containsSecret);
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private static boolean containsSecret(String text) {
        return text.contains(ISSUED_TOKEN)
                || text.contains(CACHED_TOKEN)
                || text.contains(APPROVAL_KEY)
                || text.contains("SECRET-");
    }

    private List<String> serviceMessages() {
        return logAppender.list.stream()
                .filter(event -> KisTokenService.class.getName().equals(event.getLoggerName()))
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private List<String> infoMessagesContaining(String fragment) {
        return logAppender.list.stream()
                .filter(event -> Level.INFO.equals(event.getLevel()))
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(fragment))
                .toList();
    }

    /** 모든 로그의 포맷된 메시지와, 로그에 첨부된 예외(원인 체인 포함)의 메시지를 모은다. */
    private List<String> allLoggedText() {
        List<String> texts = new ArrayList<>();
        for (ILoggingEvent event : logAppender.list) {
            texts.add(event.getFormattedMessage());
            for (IThrowableProxy proxy = event.getThrowableProxy();
                    proxy != null;
                    proxy = proxy.getCause()) {
                texts.add(String.valueOf(proxy.getMessage()));
            }
        }
        return texts;
    }

    /** 던져진 예외(원인 체인 포함)의 메시지와 toString을 모은다. */
    private static List<String> throwableTexts(Throwable... throwables) {
        List<String> texts = new ArrayList<>();
        for (Throwable root : throwables) {
            for (Throwable t = root; t != null; t = t.getCause()) {
                texts.add(String.valueOf(t.getMessage()));
                texts.add(t.toString());
            }
        }
        return texts;
    }

    private static KisTokenResponse tokenResponse(String token) {
        return new KisTokenResponse(token, "Bearer", 86_400, "2026-03-19 09:00:00");
    }
}
