package com.aaa.collector.kis.token;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import org.slf4j.Logger;

/**
 * 전체 계좌에 대해 계좌별 작업을 Virtual Thread executor로 병렬 수행하는 골격.
 *
 * <p>{@link KisTokenService}의 access_token·승인키 일괄 발급이 공유한다. 계좌별 작업의 성공·실패 처리(예외 흡수와 로그)는 호출자가 넘기는
 * {@code task} 안에서 끝나야 한다 — 이 클래스는 제출과 결과 수집만 담당한다. 인터럽트 수신 시 인터럽트 플래그를 복원하고 남은 결과 수집을 즉시 중단한다.
 *
 * <p>로그는 호출자가 넘긴 {@link Logger}로 남겨, 기존 로그의 로거 이름({@link KisTokenService})을 유지한다.
 */
final class AllAccountsTaskRunner {

    private AllAccountsTaskRunner() {}

    /**
     * 전체 계좌에 대해 {@code task}를 병렬 수행하고 모든 작업이 끝날 때까지 기다린다.
     *
     * @param log 시작·완료·인터럽트 로그를 남길 로거
     * @param label 로깅용 작업 이름
     * @param accounts 대상 계좌 목록
     * @param task 계좌별로 수행할 작업 — 예외를 밖으로 던지지 않아야 한다
     */
    static void run(
            Logger log,
            String label,
            List<KisAccountCredential> accounts,
            Consumer<KisAccountCredential> task) {
        log.info("전 계좌 {} 시작 — 계좌 수: {}", label, accounts.size());

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Void>> futures = new ArrayList<>();

            for (KisAccountCredential credential : accounts) {
                futures.add(
                        executor.submit(
                                () -> {
                                    task.accept(credential);
                                    return null;
                                }));
            }

            boolean interrupted = false;

            for (Future<Void> future : futures) {
                try {
                    future.get();
                } catch (ExecutionException e) {
                    // task 내부에서 예외를 흡수하므로 여기 도달하면 예상치 못한 오류임
                    // task 내부에서 이미 alias별 로그를 남겼으므로 여기서는 label + 타입만 기록
                    Throwable cause = e.getCause();
                    log.error(
                            "[{}] 예상치 못한 미처리 예외 (Future에서 전파됨): exceptionType={}",
                            label,
                            cause != null ? cause.getClass().getName() : "null",
                            cause);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    interrupted = true;
                    break;
                }
            }

            if (interrupted) {
                log.warn("{} 중 인터럽트 수신 — 남은 계좌 결과 수집 중단", label);
            } else {
                log.info("전 계좌 {} 완료", label);
            }
        }
    }
}
