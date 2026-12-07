package com.aaa.collector.kis.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.aaa.collector.common.safemode.SafeModeManager;
import com.aaa.collector.common.safemode.SafeModeRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

@ExtendWith(MockitoExtension.class)
@DisplayName("KisWebSocketMessageHandler")
class KisWebSocketMessageHandlerTest {

    private static final String ALIAS = "test-alias";
    private static final String TEST_KEY = "12345678901234567890123456789012"; // 32바이트
    private static final String TEST_IV = "1234567890123456"; // 16바이트

    @Mock private KisTickPublisher tickPublisher;
    @Mock private SafeModeManager webSocketSafeModeManager;
    @Mock private WebSocketSession session;

    private KisWebSocketMessageHandler handler;

    @BeforeEach
    void setUp() {
        handler = new KisWebSocketMessageHandler(ALIAS, tickPublisher, webSocketSafeModeManager);
    }

    // ──────────────────────────────────────────────────────────────────
    // 테스트 헬퍼
    // ──────────────────────────────────────────────────────────────────

    /** 주어진 평문을 AES-256-CBC로 암호화하여 Base64 문자열 반환. */
    @SuppressWarnings("PMD.SignatureDeclareThrowsException")
    private static String encrypt(String plaintext) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(TEST_KEY.getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(TEST_IV.getBytes(StandardCharsets.UTF_8)));
        return Base64.getEncoder()
                .encodeToString(cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * {@link KisWebSocketMessageHandler} 로거에 {@code appender}를 붙인 채 {@code action}을 실행한다. 실행 결과와
     * 무관하게 appender는 반드시 분리·정지한다(수집된 이벤트는 {@code appender.list}에 남는다).
     */
    private static void withHandlerLogAppender(
            ListAppender<ILoggingEvent> appender, Runnable action) {
        Logger handlerLogger = (Logger) LoggerFactory.getLogger(KisWebSocketMessageHandler.class);
        appender.start();
        handlerLogger.addAppender(appender);
        try {
            action.run();
        } finally {
            handlerLogger.detachAppender(appender);
            appender.stop();
        }
    }

    /** 호출 즉시 {@link IllegalStateException}을 던지는 인증 실패 콜백. */
    private static Runnable throwingCallback() {
        return () -> {
            throw new IllegalStateException("콜백 오류");
        };
    }

    // ──────────────────────────────────────────────────────────────────
    // Type A — 암호화 메시지
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Type A — 암호화 메시지 (encryptFlag=1)")
    class TypeAEncrypted {

        @Test
        @DisplayName("저장된 AES 키로 복호화 후 ParsedTick 발행")
        void decryptsAndPublishes() throws Exception {
            // Arrange
            String plainData = "005930^72500^72600^72400^1234567^8";
            String base64Cipher = encrypt(plainData);

            // AES 키 사전 저장
            handler.registerAesKey("H0STCNT0", new AesKey(TEST_IV, TEST_KEY));

            String raw = "1|H0STCNT0|001|" + base64Cipher;

            // Act
            handler.handleTextMessage(session, new TextMessage(raw));

            // Assert
            ArgumentCaptor<ParsedTick> tickCaptor = ArgumentCaptor.forClass(ParsedTick.class);
            verify(tickPublisher).publish(tickCaptor.capture());
            ParsedTick tick = tickCaptor.getValue();
            assertThat(tick.trId()).isEqualTo("H0STCNT0");
            assertThat(tick.data()).isEqualTo(plainData);
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // Type A — 평문 메시지
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Type A — 평문 메시지 (encryptFlag=0)")
    class TypeAPlain {

        @Test
        @DisplayName("복호화 없이 ParsedTick 발행")
        void publishesWithoutDecryption() {
            // Arrange — KIS 국내 호가 실시간 메시지 형식
            String raw = "0|H0STCNT0|001|005930^72500^72600";

            // Act
            handler.handleTextMessage(session, new TextMessage(raw));

            // Assert
            ArgumentCaptor<ParsedTick> tickCaptor = ArgumentCaptor.forClass(ParsedTick.class);
            verify(tickPublisher).publish(tickCaptor.capture());
            ParsedTick tick = tickCaptor.getValue();
            assertThat(tick.trId()).isEqualTo("H0STCNT0");
            assertThat(tick.data()).isEqualTo("005930^72500^72600");
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // Type B — PINGPONG
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Type B — PINGPONG")
    class TypeBPingPong {

        @Test
        @DisplayName("PINGPONG 수신 시 PongMessage 전송")
        void sendsPongMessage() throws Exception {
            // Arrange
            String pingpongJson = "{\"header\":{\"tr_id\":\"PINGPONG\",\"tr_key\":\"\"}}";

            // Act
            handler.handleTextMessage(session, new TextMessage(pingpongJson));

            // Assert
            verify(session).sendMessage(any(PongMessage.class));
            verify(tickPublisher, never()).publish(any());
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // Type B — 구독 성공 (rt_cd=0)
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Type B — 구독 성공 응답 (rt_cd=0)")
    class TypeBSubscribeSuccess {

        @Test
        @DisplayName("AES 키를 trId 기준으로 저장하고 실패 카운터 초기화")
        void storesAesKeyAndResetsFailureCount() {
            // Arrange
            String json =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "SUBSCRIBE SUCCESS",
                        "output": {"iv": "testiv1234567890", "key": "testkey1234567890123456789012345"}
                      }
                    }
                    """;

            // Act
            handler.handleTextMessage(session, new TextMessage(json));

            // Assert — AES 키 저장 여부 확인 (registerAesKey를 통해 간접 검증)
            AesKey stored = handler.getAesKey("H0STCNT0");
            assertThat(stored).isNotNull();
            assertThat(stored.iv()).isEqualTo("testiv1234567890");
            assertThat(stored.key()).isEqualTo("testkey1234567890123456789012345");
        }

        @Test
        @DisplayName(
                "AC-13: 구독 성공 시 webSocketSafeModeManager.resetBackoff(alias) 호출(REQ-WSRES-014)")
        void subscriptionSuccess_resetsWebSocketSafeModeBackoff() {
            // Arrange
            String json =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "SUBSCRIBE SUCCESS",
                        "output": {"iv": "testiv1234567890", "key": "testkey1234567890123456789012345"}
                      }
                    }
                    """;

            // Act
            handler.handleTextMessage(session, new TextMessage(json));

            // Assert
            verify(webSocketSafeModeManager).resetBackoff(ALIAS);
        }

        @Test
        @DisplayName(
                "REQ-WSEXIT-001: 세이프모드 활성 상태에서 구독 성공 시 webSocketSafeModeManager.exit(alias) 호출")
        void subscriptionSuccess_whileSafeModeActive_callsExit() {
            // Arrange
            when(webSocketSafeModeManager.isActive(ALIAS)).thenReturn(true);
            String json =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "SUBSCRIBE SUCCESS",
                        "output": {"iv": "testiv1234567890", "key": "testkey1234567890123456789012345"}
                      }
                    }
                    """;

            // Act
            handler.handleTextMessage(session, new TextMessage(json));

            // Assert
            verify(webSocketSafeModeManager, times(1)).exit(ALIAS);
        }

        @Test
        @DisplayName("REQ-WSEXIT-002: 세이프모드 비활성 상태에서 구독 성공 시 exit(alias) 미호출(no-op)")
        void subscriptionSuccess_whileSafeModeInactive_neverCallsExit() {
            // Arrange
            when(webSocketSafeModeManager.isActive(ALIAS)).thenReturn(false);
            String json =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "SUBSCRIBE SUCCESS",
                        "output": {"iv": "testiv1234567890", "key": "testkey1234567890123456789012345"}
                      }
                    }
                    """;

            // Act
            handler.handleTextMessage(session, new TextMessage(json));

            // Assert
            verify(webSocketSafeModeManager, never()).exit(any());
        }

        @Test
        @DisplayName("REQ-WSEXIT-003 회귀 방지: 세이프모드 활성/비활성 여부와 무관하게 resetBackoff(alias)는 항상 호출된다")
        void subscriptionSuccess_alwaysCallsResetBackoffRegardlessOfSafeModeState() {
            String json =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "SUBSCRIBE SUCCESS",
                        "output": {"iv": "testiv1234567890", "key": "testkey1234567890123456789012345"}
                      }
                    }
                    """;
            TextMessage message = new TextMessage(json);

            // Act & Assert — isActive=true인 경우
            when(webSocketSafeModeManager.isActive(ALIAS)).thenReturn(true);
            handler.handleTextMessage(session, message);
            verify(webSocketSafeModeManager, times(1)).resetBackoff(ALIAS);

            // Act & Assert — isActive=false인 경우(신규 handler 인스턴스로 상태 초기화)
            KisWebSocketMessageHandler freshHandler =
                    new KisWebSocketMessageHandler(ALIAS, tickPublisher, webSocketSafeModeManager);
            when(webSocketSafeModeManager.isActive(ALIAS)).thenReturn(false);
            freshHandler.handleTextMessage(session, message);
            verify(webSocketSafeModeManager, times(2)).resetBackoff(ALIAS);
        }

        @Test
        @DisplayName("구독 성공 응답에 output(AES 키) 누락 시 WARN 로그 기록")
        void subscriptionSuccess_missingOutput_logsWarn() {
            // Arrange — 비표준 KIS 응답: rt_cd=0이나 output 필드 자체가 없음
            ListAppender<ILoggingEvent> listAppender = new ListAppender<>();

            String json =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "SUBSCRIBE SUCCESS"
                      }
                    }
                    """;

            // Act
            withHandlerLogAppender(
                    listAppender, () -> handler.handleTextMessage(session, new TextMessage(json)));

            // Assert — output 누락 WARN 로그에 trId 포함
            boolean hasMissingOutputWarnLog =
                    listAppender.list.stream()
                            .anyMatch(
                                    event ->
                                            event.getLevel() == Level.WARN
                                                    && event.getFormattedMessage()
                                                            .contains("H0STCNT0"));
            assertThat(hasMissingOutputWarnLog).isTrue();
            assertThat(handler.getAesKey("H0STCNT0")).isNull();
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // Type B — 구독 실패 (rt_cd≠0) 반복
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Type B — 구독 실패 응답 (rt_cd≠0)")
    class TypeBSubscribeFailure {

        private static final String FAILURE_JSON =
                """
                {
                  "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                  "body": {
                    "rt_cd": "1",
                    "msg1": "SUBSCRIBE FAIL"
                  }
                }
                """;

        @Test
        @DisplayName("4회 실패 — 안전 모드 미진입")
        void fourFailures_doesNotEnterSafeMode() {
            TextMessage message = new TextMessage(FAILURE_JSON);
            for (int i = 0; i < 4; i++) {
                handler.handleTextMessage(session, message);
            }

            verify(webSocketSafeModeManager, never()).enter(any(), any());
        }

        @Test
        @DisplayName("5회 실패 — 안전 모드 진입")
        void fiveFailures_entersSafeMode() {
            TextMessage message = new TextMessage(FAILURE_JSON);
            for (int i = 0; i < 5; i++) {
                handler.handleTextMessage(session, message);
            }

            verify(webSocketSafeModeManager, times(1)).enter(any(), any());
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // disconnect 콜백 (CR-01, REQ-WS-020)
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("disconnect 콜백 — afterConnectionClosed (CR-01)")
    class DisconnectCallback {

        @Test
        @DisplayName("afterConnectionClosed 호출 시 등록된 콜백 실행")
        void afterConnectionClosedTriggersCallback() throws Exception {
            // Arrange
            Runnable callback = mock(Runnable.class);
            handler.setDisconnectCallback(callback);

            // Act
            handler.afterConnectionClosed(session, CloseStatus.NORMAL);

            // Assert
            verify(callback).run();
        }

        @Test
        @DisplayName("콜백 미등록 시 afterConnectionClosed 예외 없이 완료")
        void afterConnectionClosedWithDefaultCallbackDoesNotThrow() throws Exception {
            // Act & Assert — 기본 no-op 콜백이므로 예외 없이 완료돼야 한다
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                    () -> handler.afterConnectionClosed(session, CloseStatus.GOING_AWAY));
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // 해외 체결·호가 평문 발행 특성화 (AC-TICK-1, AC-TICK-2, AC-PLAIN-1)
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("해외 체결·호가 평문 발행")
    class OverseasPlainTickPublish {

        @Test
        @DisplayName("AC-TICK-1: 해외 체결(HDFSCNT0) 평문 → publish 호출, isDomestic=false")
        void overseasExecutionPlain_publishesWithIsDomesticFalse() {
            // Arrange — 해외 체결 평문 형식 (encryptFlag=0)
            String raw = "0|HDFSCNT0|003|DNASAAPL^150000^149500^150200^100^12345";

            // Act
            handler.handleTextMessage(session, new TextMessage(raw));

            // Assert
            ArgumentCaptor<ParsedTick> captor = ArgumentCaptor.forClass(ParsedTick.class);
            verify(tickPublisher).publish(captor.capture());
            ParsedTick tick = captor.getValue();
            assertThat(tick.trId()).isEqualTo("HDFSCNT0");
            assertThat(tick.isDomestic()).isFalse();
            assertThat(tick.trKey()).isEqualTo("DNASAAPL");
        }

        @Test
        @DisplayName("AC-TICK-2: 해외 호가(HDFSASP0) 평문 → publish 호출, isDomestic=false")
        void overseasQuotePlain_publishesWithIsDomesticFalse() {
            // Arrange — 해외 호가 평문 형식 (encryptFlag=0)
            String raw = "0|HDFSASP0|001|DNASAAPL^150000^150100^149900^149800";

            // Act
            handler.handleTextMessage(session, new TextMessage(raw));

            // Assert
            ArgumentCaptor<ParsedTick> captor = ArgumentCaptor.forClass(ParsedTick.class);
            verify(tickPublisher).publish(captor.capture());
            ParsedTick tick = captor.getValue();
            assertThat(tick.trId()).isEqualTo("HDFSASP0");
            assertThat(tick.isDomestic()).isFalse();
        }

        @Test
        @DisplayName("AC-PLAIN-1: encryptFlag=0 해외 메시지는 AES 키 미조회 (복호화 경로 미통과)")
        void encryptFlagZero_doesNotLookUpAesKey() {
            // Arrange — AES 키 미등록 상태에서 평문 메시지 전송
            // encryptFlag=1이면 aesKeys.get(trId) 조회 후 null이면 return (틱 유실)
            // encryptFlag=0이면 aesKeys 미조회 → publish 호출됨
            String raw = "0|HDFSCNT0|001|DNASAAPL^150000";

            // Act
            handler.handleTextMessage(session, new TextMessage(raw));

            // Assert — AES 키가 없어도 publish 호출됨 (평문 경로)
            verify(tickPublisher, times(1)).publish(any(ParsedTick.class));
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // Type B — UNSUB 응답
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Type B — UNSUB 응답")
    class TypeBUnsub {

        @Test
        @DisplayName("UNSUB 수신 시 예외 없이 처리 완료")
        void handlesUnsubWithoutException() {
            // Arrange
            String json =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "UNSUBSCRIBE SUCCESS"
                      }
                    }
                    """;

            // Act & Assert
            handler.handleTextMessage(session, new TextMessage(json));
            // 예외가 발생하지 않으면 성공
            verify(tickPublisher, never()).publish(any());
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // approval_key 인증 실패 식별 + 재발급 트리거 (REQ-WSRES2-006/007, AC-4/AC-5)
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Type B — approval_key 인증 실패 식별")
    class TypeBAuthFailure {

        private String subscribeFailureJson(String msg1) {
            return """
                    {
                      "header": {"tr_id": "H0STASP0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "1",
                        "msg1": "%s"
                      }
                    }
                    """
                    .replace("%s", msg1);
        }

        @Test
        @DisplayName(
                "AC-4 재현-우선(실측): msg1=\"invalid approval : <key>\"(2026-09-28 인시던트 실측,"
                        + " VictoriaLogs 66건 확인) → 인증성 실패 분기 발화(authFailureCallback +"
                        + " approvalKeyReissueCallback 각 1회 호출)")
        void realIncidentInvalidApprovalMsg1_triggersAuthFailurePath() {
            Runnable authFailureCallback = mock(Runnable.class);
            Runnable reissueCallback = mock(Runnable.class);
            handler.setAuthFailureCallback(authFailureCallback);
            handler.setApprovalKeyReissueCallback(reissueCallback);

            handler.handleTextMessage(
                    session,
                    new TextMessage(
                            subscribeFailureJson(
                                    "invalid approval : 32b39a3b-467d-4266-bf35-7709892eff52")));

            verify(authFailureCallback, times(1)).run();
            verify(reissueCallback, times(1)).run();
        }

        @Test
        @DisplayName(
                "AC-4 대조군 1(실측): msg1=\"ALREADY IN USE appkey\"(rt_cd=9, 2026-07-28 별도 인시던트"
                        + " 실측 — 동시 사용 충돌이지 키 무효화가 아니므로 명시적으로 제외) → 인증성 실패 분기 미발화")
        void realAlreadyInUseAppkeyMsg1_doesNotTriggerAuthFailurePath() {
            Runnable authFailureCallback = mock(Runnable.class);
            Runnable reissueCallback = mock(Runnable.class);
            handler.setAuthFailureCallback(authFailureCallback);
            handler.setApprovalKeyReissueCallback(reissueCallback);

            handler.handleTextMessage(
                    session, new TextMessage(subscribeFailureJson("ALREADY IN USE appkey")));

            verify(authFailureCallback, never()).run();
            verify(reissueCallback, never()).run();
        }

        @Test
        @DisplayName("AC-4 대조군 2: msg1=\"SUBSCRIBE FAIL\"(일반 구독 실패) → 인증성 실패 분기 미발화")
        void genericSubscribeFailMsg1_doesNotTriggerAuthFailurePath() {
            Runnable authFailureCallback = mock(Runnable.class);
            Runnable reissueCallback = mock(Runnable.class);
            handler.setAuthFailureCallback(authFailureCallback);
            handler.setApprovalKeyReissueCallback(reissueCallback);

            handler.handleTextMessage(
                    session, new TextMessage(subscribeFailureJson("SUBSCRIBE FAIL")));

            verify(authFailureCallback, never()).run();
            verify(reissueCallback, never()).run();
        }

        @Test
        @DisplayName(
                "AC-4 대조군 3(실측): msg1=\"UNSUBSCRIBE ERROR(not found!)\"(api-specs/kis 실측) — SUBSCRIBE"
                        + " 방향으로 상관되더라도 인증성 실패로 오분류되지 않는다")
        void realUnsubscribeErrorMsg1_doesNotTriggerAuthFailurePath() {
            Runnable authFailureCallback = mock(Runnable.class);
            Runnable reissueCallback = mock(Runnable.class);
            handler.setAuthFailureCallback(authFailureCallback);
            handler.setApprovalKeyReissueCallback(reissueCallback);

            handler.handleTextMessage(
                    session,
                    new TextMessage(subscribeFailureJson("UNSUBSCRIBE ERROR(not found!)")));

            verify(authFailureCallback, never()).run();
            verify(reissueCallback, never()).run();
        }

        @Test
        @DisplayName("AC-4 대조군 4(경계): msg1=\"\"(빈 문자열) → 인증성 실패 분기 미발화")
        void emptyMsg1_doesNotTriggerAuthFailurePath() {
            Runnable authFailureCallback = mock(Runnable.class);
            Runnable reissueCallback = mock(Runnable.class);
            handler.setAuthFailureCallback(authFailureCallback);
            handler.setApprovalKeyReissueCallback(reissueCallback);

            handler.handleTextMessage(session, new TextMessage(subscribeFailureJson("")));

            verify(authFailureCallback, never()).run();
            verify(reissueCallback, never()).run();
        }

        @Test
        @DisplayName(
                "AC-5: 인증성 실패도 subscriptionFailureCount에 반영되어 5회째 안전모드 진입(REQ-WSRES2-010"
                        + " 임계값 비상쇄 회귀 방지)")
        void authFailure_stillCountsTowardSafeModeThreshold() {
            TextMessage authFailureMessage =
                    new TextMessage(
                            subscribeFailureJson(
                                    "invalid approval : 32b39a3b-467d-4266-bf35-7709892eff52"));
            for (int i = 0; i < 5; i++) {
                handler.handleTextMessage(session, authFailureMessage);
            }

            verify(webSocketSafeModeManager, times(1)).enter(any(), any());
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // 유휴 단절 워치독 — 마지막 수신 시각 추적 (REQ-WSRES2-001, AC-1)
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("유휴 워치독 — 마지막 수신 시각 추적")
    class LastMessageReceivedTracking {

        @Test
        @DisplayName("REQ-WSRES2-001: 핸들러 생성 직후 마지막 수신 시각은 생성 시각(Clock 기준)으로 초기화된다")
        void freshHandler_initializesLastMessageReceivedAtToConstructionTime() {
            // Arrange
            Instant fixedNow = Instant.parse("2026-09-28T01:50:00Z");
            Clock fixedClock = Clock.fixed(fixedNow, ZoneId.of("Asia/Seoul"));

            // Act
            KisWebSocketMessageHandler freshHandler =
                    new KisWebSocketMessageHandler(
                            ALIAS, tickPublisher, webSocketSafeModeManager, fixedClock);

            // Assert
            assertThat(freshHandler.getLastMessageReceivedAt()).isEqualTo(fixedNow);
        }

        @Test
        @DisplayName("REQ-WSRES2-001: Type A 틱 데이터 수신 시 마지막 수신 시각이 갱신된다")
        void typeAMessage_updatesLastMessageReceivedAt() {
            // Arrange — 생성 시각보다 나중 시각을 반환하도록 Clock을 재구성
            Instant constructionTime = Instant.parse("2026-09-28T01:50:00Z");
            Instant messageTime = Instant.parse("2026-09-28T01:50:30Z");
            java.util.concurrent.atomic.AtomicReference<Instant> clockValue =
                    new java.util.concurrent.atomic.AtomicReference<>(constructionTime);
            Clock mutableClock =
                    new Clock() {
                        @Override
                        public ZoneId getZone() {
                            return ZoneId.of("Asia/Seoul");
                        }

                        @Override
                        public Clock withZone(ZoneId zone) {
                            return this;
                        }

                        @Override
                        public Instant instant() {
                            return clockValue.get();
                        }
                    };
            KisWebSocketMessageHandler clockedHandler =
                    new KisWebSocketMessageHandler(
                            ALIAS, tickPublisher, webSocketSafeModeManager, mutableClock);
            clockValue.set(messageTime);

            // Act — 평문 Type A 메시지 수신
            clockedHandler.handleTextMessage(
                    session, new TextMessage("0|H0STCNT0|001|005930^72500"));

            // Assert
            assertThat(clockedHandler.getLastMessageReceivedAt()).isEqualTo(messageTime);
        }

        @Test
        @DisplayName("REQ-WSRES2-001: PINGPONG 수신도 마지막 수신 시각 갱신에 포함된다")
        void pingPongMessage_updatesLastMessageReceivedAt() {
            // Arrange
            Instant constructionTime = Instant.parse("2026-09-28T01:50:00Z");
            Instant pingTime = Instant.parse("2026-09-28T01:50:45Z");
            java.util.concurrent.atomic.AtomicReference<Instant> clockValue =
                    new java.util.concurrent.atomic.AtomicReference<>(constructionTime);
            Clock mutableClock =
                    new Clock() {
                        @Override
                        public ZoneId getZone() {
                            return ZoneId.of("Asia/Seoul");
                        }

                        @Override
                        public Clock withZone(ZoneId zone) {
                            return this;
                        }

                        @Override
                        public Instant instant() {
                            return clockValue.get();
                        }
                    };
            KisWebSocketMessageHandler clockedHandler =
                    new KisWebSocketMessageHandler(
                            ALIAS, tickPublisher, webSocketSafeModeManager, mutableClock);
            clockValue.set(pingTime);
            String pingpongJson = "{\"header\":{\"tr_id\":\"PINGPONG\",\"tr_key\":\"\"}}";

            // Act
            clockedHandler.handleTextMessage(session, new TextMessage(pingpongJson));

            // Assert
            assertThat(clockedHandler.getLastMessageReceivedAt()).isEqualTo(pingTime);
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // Type B — exact-key 상관 (REQ-WSRES-005~010, AC-5~AC-9)
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Type B — exact-key 요청-응답 상관")
    class ExactKeyCorrelation {

        private static final String UNSUB_ERROR_JSON =
                """
                {
                  "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                  "body": {
                    "rt_cd": "1",
                    "msg1": "UNSUBSCRIBE ERROR(not found!)"
                  }
                }
                """;

        private Logger handlerLogger;
        private ListAppender<ILoggingEvent> listAppender;

        @BeforeEach
        void attachLogAppender() {
            handlerLogger = (Logger) LoggerFactory.getLogger(KisWebSocketMessageHandler.class);
            listAppender = new ListAppender<>();
            listAppender.start();
            handlerLogger.addAppender(listAppender);
        }

        @AfterEach
        void detachLogAppender() {
            handlerLogger.detachAppender(listAppender);
            listAppender.stop();
        }

        @Test
        @DisplayName("AC-5: 방향이 UNSUBSCRIBE로 기록된 키에 오류 응답 5회 연속 수신해도 세이프모드 미진입(실측 재현)")
        void unsubscribeDirection_fiveConsecutiveErrorResponses_doesNotEnterSafeMode() {
            TextMessage unsubErrorMessage = new TextMessage(UNSUB_ERROR_JSON);
            for (int i = 0; i < 5; i++) {
                handler.recordPending(
                        "H0STCNT0", "005930", KisWebSocketMessageHandler.Direction.UNSUBSCRIBE);
                handler.handleTextMessage(session, unsubErrorMessage);
            }

            verify(webSocketSafeModeManager, never()).enter(any(), any());
        }

        @Test
        @DisplayName("AC-6: 방향이 SUBSCRIBE로 기록된 키에 실패 응답 5회 연속 수신 → 세이프모드 진입(회귀 방지)")
        void subscribeDirection_fiveConsecutiveFailures_entersSafeMode() {
            String subscribeFailureJson =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "1",
                        "msg1": "SUBSCRIBE FAIL"
                      }
                    }
                    """;

            TextMessage subscribeFailureMessage = new TextMessage(subscribeFailureJson);
            for (int i = 0; i < 5; i++) {
                handler.recordPending(
                        "H0STCNT0", "005930", KisWebSocketMessageHandler.Direction.SUBSCRIBE);
                handler.handleTextMessage(session, subscribeFailureMessage);
            }

            verify(webSocketSafeModeManager, times(1)).enter(any(), any());
        }

        @Test
        @DisplayName("AC-7: 서로 다른 trKey 응답이 순서 역전되어도 exact-key로 각자 정확히 상관된다")
        void crossKeyOrderReversal_correlatesEachResponseIndependently() {
            // Arrange — 005930은 SUBSCRIBE, 000660은 UNSUBSCRIBE로 기록
            handler.recordPending(
                    "H0STCNT0", "005930", KisWebSocketMessageHandler.Direction.SUBSCRIBE);
            handler.recordPending(
                    "H0STCNT0", "000660", KisWebSocketMessageHandler.Direction.UNSUBSCRIBE);

            String unsubscribeErrorFor000660 =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "000660"},
                      "body": {
                        "rt_cd": "1",
                        "msg1": "UNSUBSCRIBE ERROR(not found!)"
                      }
                    }
                    """;
            String subscribeSuccessFor005930 =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "SUBSCRIBE SUCCESS",
                        "output": {"iv": "testiv1234567890", "key": "testkey1234567890123456789012345"}
                      }
                    }
                    """;

            // Act — 000660의 UNSUBSCRIBE 오류가 005930의 SUBSCRIBE 성공보다 먼저 도착(순서 역전)
            handler.handleTextMessage(session, new TextMessage(unsubscribeErrorFor000660));
            handler.handleTextMessage(session, new TextMessage(subscribeSuccessFor005930));

            // Assert — 세이프모드 미진입(UNSUBSCRIBE 오류가 SUBSCRIBE 실패로 오상관되지 않음) + AES 키 정상 저장
            verify(webSocketSafeModeManager, never()).enter(any(), any());
            assertThat(handler.getAesKey("H0STCNT0")).isNotNull();
        }

        @Test
        @DisplayName("AC-8: 상관 키 미발견 시 문자열 폴백 사용 + WARN 로그")
        void keyNotFound_fallsBackToStringHeuristicWithWarnLog() {
            // Arrange — recordPending 미호출(상관 정보 소실 시뮬레이션)

            // Act
            handler.handleTextMessage(session, new TextMessage(UNSUB_ERROR_JSON));

            // Assert — 문자열 휴리스틱으로 UNSUBSCRIBE 분류(카운트 미증가) + 폴백 WARN 로그
            verify(webSocketSafeModeManager, never()).enter(any(), any());
            boolean hasFallbackWarnLog =
                    listAppender.list.stream()
                            .anyMatch(
                                    event ->
                                            event.getLevel() == Level.WARN
                                                    && event.getFormattedMessage()
                                                            .contains("문자열 폴백"));
            assertThat(hasFallbackWarnLog).isTrue();
        }

        @Test
        @DisplayName("AC-9: 재구독 리플레이 경로(recordPending)로 기록된 SUBSCRIBE 성공 응답도 정상 처리된다")
        void resubscribeReplayDirection_subscribeSuccess_registersAesKeyAndResetsCount() {
            // Arrange — resubscribeAll()이 사용할 것과 동일한 경로: 전송 직전 SUBSCRIBE 방향 기록
            handler.recordPending(
                    "H0STCNT0", "005930", KisWebSocketMessageHandler.Direction.SUBSCRIBE);
            String subscribeSuccessJson =
                    """
                    {
                      "header": {"tr_id": "H0STCNT0", "tr_key": "005930"},
                      "body": {
                        "rt_cd": "0",
                        "msg1": "SUBSCRIBE SUCCESS",
                        "output": {"iv": "testiv1234567890", "key": "testkey1234567890123456789012345"}
                      }
                    }
                    """;

            // Act
            handler.handleTextMessage(session, new TextMessage(subscribeSuccessJson));

            // Assert
            assertThat(handler.getAesKey("H0STCNT0")).isNotNull();
            verify(webSocketSafeModeManager, never()).enter(any(), any());
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // approval_key 로그 유출 방지 (SPEC-COLLECTOR-WS-RESILIENCE-002 F2)
    // ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("approval_key 인증 실패 경로 — 승인키 로그 비노출(F2)")
    class AuthFailureLogRedaction {

        /** 2026-09-28 인시던트 실측 msg1에 실려 오는 승인키(UUID) — 어떤 로그에도 나타나선 안 된다. */
        private static final String LEAKED_KEY = "32b39a3b-467d-4266-bf35-7709892eff52";

        private static final String AUTH_FAILURE_JSON =
                """
                {
                  "header": {"tr_id": "H0STASP0", "tr_key": "005930"},
                  "body": {
                    "rt_cd": "1",
                    "msg1": "invalid approval : 32b39a3b-467d-4266-bf35-7709892eff52"
                  }
                }
                """;

        private Logger handlerLogger;
        private ListAppender<ILoggingEvent> listAppender;

        /** 안전모드 진입 ERROR 로그(예외 포함)는 SafeModeManager 로거가 남기므로 같은 어펜더를 함께 붙인다. */
        private Logger safeModeLogger() {
            return (Logger) LoggerFactory.getLogger(SafeModeManager.class);
        }

        @BeforeEach
        void attachLogAppender() {
            handlerLogger = (Logger) LoggerFactory.getLogger(KisWebSocketMessageHandler.class);
            listAppender = new ListAppender<>();
            listAppender.start();
            handlerLogger.addAppender(listAppender);
            safeModeLogger().addAppender(listAppender);
        }

        @AfterEach
        void detachLogAppender() {
            handlerLogger.detachAppender(listAppender);
            safeModeLogger().detachAppender(listAppender);
            listAppender.stop();
        }

        /** 캡처된 모든 로그 이벤트의 메시지 + 예외 메시지/스택 전문을 이어붙인다. */
        private String allCapturedLogText() {
            StringBuilder text = new StringBuilder();
            for (ILoggingEvent event : listAppender.list) {
                text.append(event.getFormattedMessage()).append('\n');
                if (event.getThrowableProxy() != null) {
                    text.append(ThrowableProxyUtil.asString(event.getThrowableProxy()))
                            .append('\n');
                }
            }
            return text.toString();
        }

        @Test
        @DisplayName("F2 재현-우선: 인증 실패 WARN 로그에 승인키가 없고 trId와 고정 분류 토큰이 남는다")
        void authFailure_warnLog_omitsApprovalKey_keepsTrIdAndClassification() {
            // Act
            handler.handleTextMessage(session, new TextMessage(AUTH_FAILURE_JSON));

            // Assert
            assertThat(allCapturedLogText()).doesNotContain(LEAKED_KEY);
            boolean hasClassifiedWarn =
                    listAppender.list.stream()
                            .anyMatch(
                                    event ->
                                            event.getLevel() == Level.WARN
                                                    && event.getFormattedMessage()
                                                            .contains("H0STASP0")
                                                    && event.getFormattedMessage()
                                                            .contains("INVALID_APPROVAL"));
            assertThat(hasClassifiedWarn).isTrue();
        }

        @Test
        @DisplayName("F2 재현-우선: 연속 5회 실패로 안전모드 진입 시 예외 메시지·스택·ERROR 로그에도 승인키가 없다")
        void authFailure_safeModeEntryPath_omitsApprovalKeyFromExceptionAndErrorLog() {
            // Arrange — 실제 SafeModeManager(레거시 생성자)가 진입 시 cause를 ERROR로 남긴다
            SafeModeManager realSafeModeManager =
                    new SafeModeManager(
                            mock(SafeModeRepository.class), new SimpleMeterRegistry(), "ws");
            KisWebSocketMessageHandler realHandler =
                    new KisWebSocketMessageHandler(ALIAS, tickPublisher, realSafeModeManager);
            TextMessage authFailureMessage = new TextMessage(AUTH_FAILURE_JSON);

            // Act
            for (int i = 0; i < 5; i++) {
                realHandler.handleTextMessage(session, authFailureMessage);
            }

            // Assert — 진입 ERROR 로그가 실제로 남았음을 확인한 뒤(공허한 통과 방지) 유출 여부를 단언
            boolean hasSafeModeEntryError =
                    listAppender.list.stream()
                            .anyMatch(
                                    event ->
                                            event.getLevel() == Level.ERROR
                                                    && event.getThrowableProxy() != null);
            assertThat(hasSafeModeEntryError).isTrue();
            assertThat(allCapturedLogText()).doesNotContain(LEAKED_KEY);
        }

        @Test
        @DisplayName("F2: SUBSCRIBE 대신 UNSUBSCRIBE로 상관된 인증 실패 응답의 로그에도 승인키가 없다")
        void authFailure_correlatedAsUnsubscribe_omitsApprovalKey() {
            // Arrange
            handler.recordPending(
                    "H0STASP0", "005930", KisWebSocketMessageHandler.Direction.UNSUBSCRIBE);

            // Act
            handler.handleTextMessage(session, new TextMessage(AUTH_FAILURE_JSON));

            // Assert
            assertThat(listAppender.list).isNotEmpty();
            assertThat(allCapturedLogText()).doesNotContain(LEAKED_KEY);
        }

        @Test
        @DisplayName("F2: 인증 실패 처리 중 콜백이 예외를 던져 파싱 오류 로그가 남아도 원문 승인키가 없다")
        void authFailure_whenCallbackThrows_parseErrorLogOmitsApprovalKey() {
            // Arrange
            handler.setAuthFailureCallback(throwingCallback());

            // Act
            handler.handleTextMessage(session, new TextMessage(AUTH_FAILURE_JSON));

            // Assert
            boolean hasParseErrorLog =
                    listAppender.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR);
            assertThat(hasParseErrorLog).isTrue();
            assertThat(allCapturedLogText()).doesNotContain(LEAKED_KEY);
        }
    }
}
