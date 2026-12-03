package com.aaa.collector.kis.token;

import com.aaa.collector.common.retry.RetryExecutor;
import com.aaa.collector.common.retry.Sleeper;
import com.aaa.collector.common.safemode.SafeModeManager;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * KIS API 액세스 토큰의 발급·갱신·조회를 담당하는 서비스.
 *
 * <p>계좌별 {@link Lock}으로 동시 발급을 방지하고, 지수 백오프 재시도를 수행한다. 최종 실패 시 {@link SafeModeManager}에 안전 모드 진입을
 * 위임한다.
 *
 * <p>토큰은 Redis에 저장되며, 두 발급 경로를 병행한다(SPEC-COLLECTOR-TOKEN-002).
 *
 * <ul>
 *   <li>강제 발급({@link #issueAllTokens()}·{@link #forceIssueOne(KisAccountCredential)}) — 토큰 스케줄러가 매일
 *       08:10 KST에 호출하며, 캐시 유무와 무관하게 KIS를 호출해 응답 토큰으로 캐시를 덮어쓴다.
 *   <li>지연 발급({@link #getValidToken(String)}) — 캐시가 있으면 KIS를 호출하지 않고, 없을 때만 계좌 잠금 아래에서 발급한다.
 * </ul>
 *
 * <p>캐시 수명은 응답 만료시각 −5분이다(0 이하이면 1시간).
 */
@Slf4j
@Service
@SuppressWarnings("PMD.AvoidCatchingGenericException")
public class KisTokenService {

    private static final int MAX_ATTEMPTS = 3;
    private static final long BASE_DELAY_MS = 1_000L;
    private static final Duration EXPIRY_SAFETY_MARGIN = Duration.ofMinutes(5);
    private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(60);
    private static final DateTimeFormatter TOKEN_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final KisProperties kisProperties;
    private final KisTokenClient kisTokenClient;
    private final KisTokenRepository kisTokenRepository;
    private final SafeModeManager safeModeManager;
    private final Sleeper sleeper;
    private final Clock clock;
    private final Map<String, Lock> accountLocks;

    public KisTokenService(
            KisProperties kisProperties,
            KisTokenClient kisTokenClient,
            KisTokenRepository kisTokenRepository,
            @Qualifier("tokenSafeModeManager") SafeModeManager safeModeManager,
            Sleeper sleeper,
            Clock clock,
            LockFactory lockFactory) {
        this.kisProperties = kisProperties;
        this.kisTokenClient = kisTokenClient;
        this.kisTokenRepository = kisTokenRepository;
        this.safeModeManager = safeModeManager;
        this.sleeper = sleeper;
        this.clock = clock;
        this.accountLocks = buildAccountLocks(kisProperties, lockFactory);
    }

    // PMD.UseConcurrentHashMap: 생성자에서 1회 호출되는 빌드 전용 메서드.
    // HashMap은 로컬 변수이며 Map.copyOf()로 즉시 불변 맵으로 교체된다.
    // ruleset 전역 제외 시 Virtual Threads 환경의 실제 동시성 버그를 놓칠 수 있어 메서드 단위로 억제한다.
    @SuppressWarnings("PMD.UseConcurrentHashMap")
    private static Map<String, Lock> buildAccountLocks(
            KisProperties properties, LockFactory lockFactory) {
        Map<String, Lock> locks = new HashMap<>();
        for (KisAccountCredential account : properties.accounts()) {
            locks.put(account.alias(), lockFactory.create(account.alias()));
        }
        return Map.copyOf(locks);
    }

    /**
     * 단일 계좌에 대해 토큰을 발급한다.
     *
     * <p>계좌별 {@link Lock}으로 동시 발급을 방지하며, 실패 시 {@link
     * com.aaa.collector.common.retry.ExponentialBackoff} 지연 후 최대 {@value MAX_ATTEMPTS}회 재시도한다. 모든
     * 시도가 실패하면 안전 모드에 진입하고 {@link KisTokenIssueException}을 던진다.
     *
     * <p><b>Double-checked locking:</b> 다수 스레드가 동시에 캐시 미스를 감지하고 이 메서드에 진입할 수 있다. 락 획득 후 Redis를
     * 재확인하여, 선행 스레드가 이미 토큰을 발급·저장했다면 KIS API를 호출하지 않고 캐시된 토큰을 즉시 반환한다.
     *
     * <p><b>tryLock 타임아웃:</b> 60초({@link #LOCK_TIMEOUT}) 내에 락을 획득하지 못하면 {@link
     * KisTokenIssueException}을 던진다. 타임아웃은 최악의 시나리오(연결 5초 + 읽기 10초) × 3회 + 백오프 3초 ≈ 48초를 고려하여 설정한다.
     *
     * @param credential 토큰을 발급받을 계좌 자격증명
     * @return 발급된 액세스 토큰 문자열 (캐시 히트 시 캐시된 토큰, 캐시 미스 시 새로 발급된 토큰)
     * @throws KisTokenIssueException 락 획득 타임아웃, 인터럽트, 또는 최대 재시도 횟수 소진 후에도 발급 실패 시
     * @throws KisApiResponseException KIS API 응답 검증 실패 시 (재시도 없이 즉시 전파)
     */
    public String issueOne(KisAccountCredential credential) {
        String alias = credential.alias();
        Lock lock = acquireLock(alias);

        try {
            // Double-checked locking: 다른 스레드가 이미 토큰을 발급했을 수 있음
            Optional<String> existing = kisTokenRepository.findToken(alias);
            if (existing.isPresent()) {
                log.info("[{}] 잠금 후 재확인 — 캐시 토큰 재사용, KIS 미호출", alias);
                return existing.get();
            }
            IssuedToken issued = issueWithRetry(credential, alias, this::enterSafeMode);
            log.info("[{}] 토큰 지연 발급 완료 (만료시각={})", alias, issued.expiredAt());
            return issued.token();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 단일 계좌에 대해 캐시 유무와 무관하게 KIS 발급 API를 호출한다(강제 발급, SPEC-COLLECTOR-TOKEN-002 REQ-TOKEN2-006).
     *
     * <p>{@link #issueOne(KisAccountCredential)}과 같은 계좌별 {@link Lock} 아래에서 직렬화되므로, 강제 발급이 잠금을 쥔 동안
     * 들어온 지연 발급은 잠금 해제 후 재확인에서 강제 발급이 저장한 토큰을 재사용한다. 직전 캐시 토큰은 비교용 지역 변수로만 읽으며, KIS가 유효한 응답을 돌려주면
     * 직전과 같은 토큰이어도 성공으로 처리해 저장한다(KIS 6시간 규칙상 같은 토큰이 돌아올 수 있다).
     *
     * @param credential 토큰을 발급받을 계좌 자격증명
     * @return KIS가 돌려준 액세스 토큰 문자열
     * @throws KisTokenIssueException 락 획득 타임아웃, 인터럽트, 또는 최대 재시도 횟수 소진 시
     * @throws KisApiResponseException KIS API 응답 검증 실패 시 (재시도 없이 즉시 전파)
     */
    public String forceIssueOne(KisAccountCredential credential) {
        String alias = credential.alias();
        Lock lock = acquireLock(alias);

        try {
            Optional<String> previous = kisTokenRepository.findToken(alias);
            IssuedToken issued =
                    issueWithRetry(credential, alias, this::keepCachedTokenOrEnterSafeMode);
            log.info(
                    "[{}] 토큰 강제 발급 완료 (직전 캐시 대비={}, 만료시각={})",
                    alias,
                    issued.comparedTo(previous),
                    issued.expiredAt());
            return issued.token();
        } finally {
            lock.unlock();
        }
    }

    private Lock acquireLock(String alias) {
        Lock lock = accountLocks.get(alias);
        try {
            if (!lock.tryLock(LOCK_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                throw new KisTokenIssueException(
                        alias, new TimeoutException("락 획득 타임아웃: " + alias));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KisTokenIssueException(alias, e);
        }
        return lock;
    }

    /**
     * 재시도 정책을 적용해 토큰을 발급한다.
     *
     * @param onExhausted 재시도 소진(retryable 예외로 최종 실패) 시 호출할 처리 — 지연 경로는 안전 모드 진입, 강제 경로는 정책 B
     */
    private IssuedToken issueWithRetry(
            KisAccountCredential credential,
            String alias,
            BiConsumer<String, Exception> onExhausted) {
        // 토큰 발급 재시도 정책: KisApiResponseException은 permanent(즉시 전파), 그 외는 retryable.
        // (기존 수동 loop: catch(Exception) + KisApiResponseException 즉시 전파 동작 보존)
        try {
            return new RetryExecutor(
                            MAX_ATTEMPTS,
                            BASE_DELAY_MS,
                            sleeper,
                            ex -> !(ex instanceof KisApiResponseException))
                    .execute(() -> requestAndSaveToken(credential, alias));
        } catch (KisApiResponseException ex) {
            // permanent 예외 — RetryExecutor가 즉시 전파, 여기서 재전파
            throw ex;
        } catch (InterruptedException ie) {
            // 인터럽트 — 플래그 복원 후 KisTokenIssueException으로 변환
            Thread.currentThread().interrupt();
            throw new KisTokenIssueException(alias, ie);
        } catch (Exception ex) {
            // 소진 후 마지막 retryable 예외 — 경로별 처리 후 KisTokenIssueException으로 변환
            onExhausted.accept(alias, ex);
            throw new KisTokenIssueException(alias, ex);
        }
    }

    /** 지연 경로의 재시도 소진 처리: 안전 모드에 들어간다. */
    private void enterSafeMode(String alias, Exception cause) {
        log.warn("[{}] 토큰 발급 재시도 소진 — SafeMode 진입", alias, cause);
        safeModeManager.enter(alias, cause);
    }

    /**
     * 강제 경로의 재시도 소진 처리(정책 B, REQ-TOKEN2-010·011).
     *
     * <p>판정은 실패 확정 시점의 캐시 유무로 한다 — 재시도 도중 캐시가 만료됐을 수 있으므로 시작 시점 조회값을 쓰지 않는다. 캐시가 남아 있으면 그 토큰으로 계속
     * 동작할 수 있으므로 캐시를 건드리지 않고 안전 모드에도 들어가지 않는다. 캐시가 없으면 지연 경로와 똑같이 안전 모드에 들어간다.
     */
    private void keepCachedTokenOrEnterSafeMode(String alias, Exception cause) {
        if (kisTokenRepository.findToken(alias).isPresent()) {
            log.warn("[{}] 토큰 강제 발급 실패 — 기존 캐시 토큰 유지, SafeMode 미진입", alias, cause);
            return;
        }
        enterSafeMode(alias, cause);
    }

    private IssuedToken requestAndSaveToken(KisAccountCredential credential, String alias) {
        KisTokenResponse response = kisTokenClient.requestToken(credential);

        validateResponse(alias, response);

        LocalDateTime expiredAt;
        try {
            expiredAt =
                    LocalDateTime.parse(response.accessTokenTokenExpired(), TOKEN_TIME_FORMATTER);
        } catch (DateTimeParseException e) {
            throw new KisApiResponseException(
                    alias, "accessTokenTokenExpired 파싱 실패: " + e.getMessage(), e);
        }
        Duration ttl = calculateTtl(alias, expiredAt);

        String token = response.accessToken();
        kisTokenRepository.saveToken(alias, token, ttl);

        // 발급 성공 시 백오프 수준은 안전 모드 활성 여부와 무관하게 무조건 리셋한다(REQ-SAFEMODE-005, D-F).
        // TTL 자연만료로 이미 isActive=false로 복귀한 키가 재시도 성공하는 경로(가장 흔한 회복 경로)에서도
        // stale 백오프 레벨이 남지 않도록 하기 위함이다(SPEC-COLLECTOR-SAFEMODE-001 §3 D-5).
        // 안전 모드 해제(exit)는 종전과 동일하게 활성 상태였을 때만 수행한다.
        // 정상 경로(안전 모드 OFF)에서도 isActive()로 Redis GET이 1회 발생하지만,
        // 일 1회·5개 계좌 규모에서 무시할 수 있는 비용이므로 현행 유지.
        safeModeManager.resetBackoff(alias);
        if (safeModeManager.isActive(alias)) {
            safeModeManager.exit(alias);
        }

        return new IssuedToken(token, expiredAt);
    }

    /**
     * 발급 결과(토큰 + 응답 만료시각). 성공 로그는 호출 경로(강제/지연)별로 남기므로 여기서 함께 돌려준다.
     *
     * <p>토큰 값이 로그·예외 메시지로 새지 않도록 {@link #toString()}은 만료시각만 노출한다(REQ-TOKEN2-014).
     */
    private record IssuedToken(String token, LocalDateTime expiredAt) {

        /** 직전 캐시 토큰과 비교한 결과만 돌려준다(없음/같음/다름). 토큰 값 자체는 밖으로 내보내지 않는다(REQ-TOKEN2-014). */
        String comparedTo(Optional<String> previous) {
            if (previous.isEmpty()) {
                return "없음";
            }
            return previous.get().equals(token) ? "같음" : "다름";
        }

        @Override
        public String toString() {
            return "IssuedToken[expiredAt=" + expiredAt + "]";
        }
    }

    private Duration calculateTtl(String alias, LocalDateTime expiredAt) {
        Duration ttl =
                Duration.between(LocalDateTime.now(clock), expiredAt).minus(EXPIRY_SAFETY_MARGIN);
        if (ttl.isNegative() || ttl.isZero()) {
            log.warn("[{}] 계산된 TTL이 0 이하 — 기본 TTL 1시간 사용 (만료시각={})", alias, expiredAt);
            return Duration.ofHours(1);
        }
        return ttl;
    }

    /**
     * 전체 계좌에 대해 병렬로 REST access_token을 강제 발급한다(SPEC-COLLECTOR-TOKEN-002 REQ-TOKEN2-006).
     *
     * <p>캐시에 토큰이 있어도 계좌마다 KIS 발급 API를 호출하고, 응답 토큰으로 캐시를 덮어쓴다. 계좌별 작업은 {@link
     * #forceIssueOne(KisAccountCredential)}이 맡으며(지연 발급과 같은 계좌 잠금 + 3회 재시도), 직전 캐시와의 비교
     * 결과(없음/같음/다름)를 로그로 남긴다. KIS가 직전과 같은 토큰을 돌려줘도 성공이다.
     *
     * <p>재시도 소진 시 정책 B를 따른다 — 실패 확정 시점에 해당 계좌 캐시에 토큰이 있으면 그 토큰을 유지하고 SafeMode에 진입하지 않으며, 없으면
     * SafeMode에 진입한다. 응답 검증 실패·잠금 타임아웃·인터럽트는 재시도 소진이 아니므로 SafeMode에 진입하지 않는다. 개별 계좌 실패는 흡수(경고 로그)하여
     * 다른 계좌를 막지 않는다(부분 실패 허용).
     *
     * <p>{@code KisTokenScheduler}의 평일·주말 08:10 KST 작업이 호출하며, SafeMode 활성 여부와 무관하게 발급을 시도하는 일일 플로어
     * 역할(SPEC-COLLECTOR-SAFEMODE-001 REQ-SAFEMODE-009~011)을 유지한다.
     */
    // @MX:ANCHOR: [AUTO] REST access_token 전 계좌 강제 발급 진입점 — 평일/주말 08:10 토큰 스케줄러가 호출
    // @MX:REASON: SPEC-COLLECTOR-TOKEN-002 REQ-TOKEN2-006·010 — 캐시와 무관하게 KIS를 호출해 토큰을 교체한다.
    // 재시도 소진 시 정책 B(캐시 있으면 유지·SafeMode 미진입, 없으면 SafeMode 진입)를 적용한다.
    // SafeMode 무시 일일 플로어(REQ-SAFEMODE-009~011)
    // @MX:SPEC: SPEC-COLLECTOR-TOKEN-002, SPEC-COLLECTOR-SAFEMODE-001
    public void issueAllTokens() {
        runForAllAccounts("access_token 강제 발급", this::forceIssueOne);
    }

    /**
     * 전체 계좌에 대해 병렬로 WebSocket 승인키를 발급한다.
     *
     * <p>Virtual Thread executor를 사용하며, 개별 계좌 발급 실패는 경고 로그 후 다음 계좌로 진행한다(부분 실패 허용). 인터럽트 수신 시 인터럽트
     * 플래그를 복원하고 남은 결과 수집을 즉시 중단한다.
     */
    public void issueAllApprovalKeys() {
        runForAllAccounts(
                "승인키 발급",
                credential -> {
                    KisApprovalKeyResponse response = kisTokenClient.requestApprovalKey(credential);
                    kisTokenRepository.saveApprovalKey(credential.alias(), response.approvalKey());
                });
    }

    /**
     * 전체 계좌에 대해 {@code task}를 병렬 수행한다({@link AllAccountsTaskRunner}에 위임).
     *
     * <p>{@link #issueAllTokens()}와 {@link #issueAllApprovalKeys()}가 공유한다. 개별 계좌 작업 실패는 여기서 흡수(경고
     * 로그)하여 한 계좌 실패가 다른 계좌를 막지 않는다(부분 실패 허용, 전체 미실패). 작업이 예외 없이 끝난 계좌만 성공으로 기록한다.
     *
     * @param label 로깅용 작업 이름
     * @param task 계좌별로 수행할 작업
     */
    private void runForAllAccounts(String label, Consumer<KisAccountCredential> task) {
        AllAccountsTaskRunner.run(
                log,
                label,
                kisProperties.accounts(),
                credential -> {
                    try {
                        task.accept(credential);
                        log.info("[{}] {} 성공", credential.alias(), label);
                    } catch (Exception e) {
                        log.warn("[{}] {} 실패", credential.alias(), label, e);
                    }
                });
    }

    /**
     * WebSocket 승인키를 강제 재발급하고 반환한다 (REQ-WS-042).
     *
     * <p>Redis 캐시를 무시하고 KIS API {@code /oauth2/Approval}를 즉시 호출한다. WebSocket handshake 실패(401 등) 시
     * {@link com.aaa.collector.kis.websocket.KisWebSocketSessionManager}에서 호출된다.
     *
     * @param alias 계정 식별자
     * @return 새로 발급된 WebSocket 승인키 문자열
     * @throws IllegalArgumentException 등록되지 않은 alias인 경우
     */
    public String reissueApprovalKey(String alias) {
        KisAccountCredential credential = findCredential(alias);
        KisApprovalKeyResponse response = kisTokenClient.requestApprovalKey(credential);
        kisTokenRepository.saveApprovalKey(alias, response.approvalKey());
        log.info("[{}] approval_key 강제 재발급 완료", alias);
        return response.approvalKey();
    }

    /**
     * 캐시된 WebSocket 승인키를 무효화한다(REQ-WSRES2-007).
     *
     * <p>구독 응답으로 approval_key 인증 실패가 확인되면(예: {@code msg1="invalid approval : <key>"}), KIS 서버측에서 이미
     * 무효화된 캐시 키를 이후 재연결 시도가 재사용하지 않도록 즉시 삭제한다(SPEC-COLLECTOR-WS-RESILIENCE-002). {@link
     * com.aaa.collector.kis.websocket.KisWebSocketSessionManager}가 인증 실패 감지 직후 이 메서드를 호출한 뒤 {@link
     * #reissueApprovalKey(String)}로 새 승인키를 즉시 발급하여 살아있는 세션에 주입한다.
     *
     * @param alias 계정 식별자
     */
    public void invalidateApprovalKey(String alias) {
        kisTokenRepository.deleteApprovalKey(alias);
    }

    /**
     * 유효한 WebSocket 승인키를 반환하는 Lazy 갱신 진입점.
     *
     * <p>Redis에 승인키가 존재하면 그대로 반환한다. 존재하지 않으면 {@link KisTokenClient#requestApprovalKey}를 호출하여 새 승인키를
     * 발급하고 저장한 뒤 반환한다.
     *
     * @param alias 계정 식별자
     * @return 유효한 WebSocket 승인키 문자열
     * @throws IllegalArgumentException 등록되지 않은 alias인 경우
     */
    public String getValidApprovalKey(String alias) {
        return kisTokenRepository
                .findApprovalKey(alias)
                .orElseGet(
                        () -> {
                            KisAccountCredential credential = findCredential(alias);
                            KisApprovalKeyResponse response =
                                    kisTokenClient.requestApprovalKey(credential);
                            kisTokenRepository.saveApprovalKey(alias, response.approvalKey());
                            return response.approvalKey();
                        });
    }

    /**
     * 유효한 토큰을 반환하는 Lazy 갱신 진입점.
     *
     * <p>Redis에 토큰이 존재하면 그대로 반환한다. 토큰이 만료되었거나 존재하지 않으면 {@link #issueOne(KisAccountCredential)}을
     * 호출하여 새 토큰을 발급한다.
     *
     * @param alias 계정 식별자
     * @return 유효한 액세스 토큰 문자열
     * @throws IllegalArgumentException 등록되지 않은 alias인 경우
     * @throws KisTokenIssueException 토큰 발급 최종 실패 시
     */
    public String getValidToken(String alias) {
        // 캐시 히트(다수 경로)는 락 없이 즉시 반환. 캐시 미스 시 issueOne() 내부 DCL에서 findToken()을 재호출하므로
        // Redis GET이 2회 발생하지만, 락 경쟁 없는 빠른 경로를 위한 의도적 트레이드오프.
        return kisTokenRepository.findToken(alias).orElseGet(() -> issueOne(findCredential(alias)));
    }

    private KisAccountCredential findCredential(String alias) {
        return kisProperties.accounts().stream()
                .filter(a -> a.alias().equals(alias))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("등록되지 않은 alias: " + alias));
    }

    private void validateResponse(String alias, KisTokenResponse response) {
        if (response == null) {
            throw new KisApiResponseException(alias, "응답이 null");
        }
        if (isNullOrBlank(response.accessToken())) {
            throw new KisApiResponseException(alias, "accessToken이 null 또는 blank");
        }
        if (isNullOrBlank(response.accessTokenTokenExpired())) {
            throw new KisApiResponseException(alias, "accessTokenTokenExpired가 null 또는 blank");
        }
    }

    private boolean isNullOrBlank(String value) {
        return value == null || value.isBlank();
    }
}
