package com.aaa.collector.kis.token;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@DisplayName("AllAccountsTaskRunner — 전 계좌 병렬 수행 골격")
class AllAccountsTaskRunnerTest {

    private static final KisAccountCredential ACCOUNT_A =
            new KisAccountCredential("a", "11111111", "key-a", "secret-a");
    private static final KisAccountCredential ACCOUNT_B =
            new KisAccountCredential("b", "22222222", "key-b", "secret-b");

    private Logger logger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void attach() {
        logger = (Logger) LoggerFactory.getLogger(AllAccountsTaskRunnerTest.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        appender.stop();
    }

    /** 계좌 A에서는 {@link IllegalStateException}을 던지고, 그 외 계좌는 {@code visited}에 별칭을 기록하는 작업. */
    private static Consumer<KisAccountCredential> failOnAccountA(Set<String> visited) {
        return c -> {
            if (ACCOUNT_A.equals(c)) {
                throw new IllegalStateException("boom");
            }
            visited.add(c.alias());
        };
    }

    @Test
    @DisplayName("모든 계좌에 대해 작업을 1회씩 수행하고 시작·완료 로그를 남긴다")
    void run_executesTaskForEveryAccount() {
        Set<String> visited = ConcurrentHashMap.newKeySet();

        AllAccountsTaskRunner.run(
                logger, "작업", List.of(ACCOUNT_A, ACCOUNT_B), c -> visited.add(c.alias()));

        assertThat(visited).containsExactlyInAnyOrder("a", "b");
        assertThat(messages(Level.INFO)).contains("전 계좌 작업 시작 — 계좌 수: 2", "전 계좌 작업 완료");
    }

    @Test
    @DisplayName("작업이 예외를 밖으로 던지면 error 로그만 남기고 다른 계좌 결과 수집을 계속한다")
    void run_unexpectedTaskException_logsErrorAndContinues() {
        // Arrange
        Set<String> visited = ConcurrentHashMap.newKeySet();

        // Act
        AllAccountsTaskRunner.run(
                logger, "작업", List.of(ACCOUNT_A, ACCOUNT_B), failOnAccountA(visited));

        // Assert
        assertThat(visited).containsExactly("b");
        assertThat(messages(Level.ERROR))
                .containsExactly(
                        "[작업] 예상치 못한 미처리 예외 (Future에서 전파됨):"
                                + " exceptionType=java.lang.IllegalStateException");
        assertThat(messages(Level.INFO)).contains("전 계좌 작업 완료");
    }

    @Test
    @DisplayName("결과 수집 중 인터럽트를 받으면 플래그를 복원하고 수집을 중단한다")
    void run_interruptedWhileCollecting_restoresFlagAndStops() throws InterruptedException {
        // Arrange
        // future.get()은 작업이 아직 끝나지 않았을 때만 인터럽트를 확인한다. 작업이 먼저 끝나면 예외 없이 반환하므로,
        // 인터럽트(executor close의 shutdownNow)를 받기 전에는 끝나지 않는 작업을 둔다.
        CountDownLatch neverReleased = new CountDownLatch(1);
        AtomicBoolean interruptRestored = new AtomicBoolean(false);
        Thread caller =
                Thread.ofVirtual()
                        .unstarted(
                                () -> {
                                    Thread.currentThread().interrupt();
                                    AllAccountsTaskRunner.run(
                                            logger,
                                            "작업",
                                            List.of(ACCOUNT_A),
                                            c -> awaitInterrupt(neverReleased));
                                    interruptRestored.set(Thread.currentThread().isInterrupted());
                                });

        // Act
        caller.start();
        caller.join(5000);

        // Assert
        assertThat(interruptRestored.get()).isTrue();
        assertThat(messages(Level.WARN)).containsExactly("작업 중 인터럽트 수신 — 남은 계좌 결과 수집 중단");
    }

    private static void awaitInterrupt(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<String> messages(Level level) {
        return appender.list.stream()
                .filter(event -> level.equals(event.getLevel()))
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }
}
