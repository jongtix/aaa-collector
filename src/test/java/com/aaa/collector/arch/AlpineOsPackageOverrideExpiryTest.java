package com.aaa.collector.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code Dockerfile} 런타임 스테이지의 {@code apk upgrade} 타겟 패키지가 방치되지 않도록 강제하는 패키지별 만료 게이트.
 *
 * <p>베이스 이미지({@code eclipse-temurin:21-jre-alpine})는 digest로 고정돼 있어 재현 가능하지만, 그 안에 내장된 Alpine OS
 * 패키지는 이미지가 리빌드되기 전까지 그대로 남는다. 최신 digest조차 CVE 공개일 이전 빌드라 동일하게 취약하고 Alpine 저장소에는 수정판이 이미 배포돼 있을 때,
 * digest 재고정 대신 {@code Dockerfile}에서 해당 패키지만 타겟 업그레이드한다.
 *
 * <p>패키지(CVE 묶음)마다 기한 상수와 테스트 메서드를 따로 둔다. 각 기한은 다른 패키지와 독립이라, 한 패키지의 기한이 지나도 그 패키지만 확인하고 지우거나 연장하면
 * 된다. 기한은 해당 패키지를 추가하거나 마지막으로 재확인한 날로부터 14일이다.
 *
 * <p><b>만료 시 조치</b>: 베이스 이미지가 리빌드되어 해당 패키지의 수정판 이상을 기본 포함하는지 {@code docker pull}+{@code apk info}로
 * 확인한다. 흡수했다면 {@code Dockerfile}의 {@code apk upgrade} 줄에서 그 패키지와 이 클래스의 해당 상수·메서드를 함께 삭제한다(모두 삭제되면
 * {@code RUN} 줄과 클래스째 삭제). 아직 미흡수라면 해당 기한을 14일 뒤로 갱신한다.
 */
class AlpineOsPackageOverrideExpiryTest {

    /** openssl·libcrypto3·libssl3 — CVE-2026-14456, 수정판 openssl 3.5.8-r0 이상(재점검 기준 3.5.10-r0). */
    private static final LocalDate OPENSSL_REVIEW_BY = LocalDate.of(2026, 12, 23);

    /** libexpat — CVE-2026-76956/76957, 수정판 2.8.4-r0 이상. */
    private static final LocalDate LIBEXPAT_REVIEW_BY = LocalDate.of(2026, 12, 23);

    /** brotli-libs — CVE-2026-111497, 수정판 1.2.1-r0 이상. */
    private static final LocalDate BROTLI_REVIEW_BY = LocalDate.of(2026, 12, 23);

    /** busybox·busybox-binsh·ssl_client — CVE-2026-140044, 수정판 1.37.0-r32 이상. */
    private static final LocalDate BUSYBOX_REVIEW_BY = LocalDate.of(2026, 12, 23);

    /** sqlite-libs — CVE-2026-119373/119374/119379, 수정판 3.54.1-r0 이상. */
    private static final LocalDate SQLITE_REVIEW_BY = LocalDate.of(2026, 12, 23);

    @Test
    @DisplayName("openssl 계열 타겟 업그레이드 검토 기한이 지나지 않아야 한다")
    void opensslOverrideMustBeReviewedBeforeExpiry() {
        assertNotExpired(
                OPENSSL_REVIEW_BY,
                "openssl/libcrypto3/libssl3",
                "CVE-2026-14456",
                "openssl >= 3.5.10-r0",
                "OPENSSL_REVIEW_BY");
    }

    @Test
    @DisplayName("libexpat 타겟 업그레이드 검토 기한이 지나지 않아야 한다")
    void libexpatOverrideMustBeReviewedBeforeExpiry() {
        assertNotExpired(
                LIBEXPAT_REVIEW_BY,
                "libexpat",
                "CVE-2026-76956/76957",
                "libexpat >= 2.8.4-r0",
                "LIBEXPAT_REVIEW_BY");
    }

    @Test
    @DisplayName("brotli-libs 타겟 업그레이드 검토 기한이 지나지 않아야 한다")
    void brotliOverrideMustBeReviewedBeforeExpiry() {
        assertNotExpired(
                BROTLI_REVIEW_BY,
                "brotli-libs",
                "CVE-2026-111497",
                "brotli-libs >= 1.2.1-r0",
                "BROTLI_REVIEW_BY");
    }

    @Test
    @DisplayName("busybox 계열 타겟 업그레이드 검토 기한이 지나지 않아야 한다")
    void busyboxOverrideMustBeReviewedBeforeExpiry() {
        assertNotExpired(
                BUSYBOX_REVIEW_BY,
                "busybox/busybox-binsh/ssl_client",
                "CVE-2026-140044",
                "busybox >= 1.37.0-r32",
                "BUSYBOX_REVIEW_BY");
    }

    @Test
    @DisplayName("sqlite-libs 타겟 업그레이드 검토 기한이 지나지 않아야 한다")
    void sqliteOverrideMustBeReviewedBeforeExpiry() {
        assertNotExpired(
                SQLITE_REVIEW_BY,
                "sqlite-libs",
                "CVE-2026-119373/119374/119379",
                "sqlite-libs >= 3.54.1-r0",
                "SQLITE_REVIEW_BY");
    }

    private static void assertNotExpired(
            LocalDate reviewBy, String packages, String cves, String fixed, String constantName) {
        assertThat(LocalDate.now())
                .as(
                        "Dockerfile의 %s apk upgrade(%s 대응) 검토 기한이 지났다. "
                                + "eclipse-temurin:21-jre-alpine 최신 digest가 %s를 이미 포함하는지 확인하고, "
                                + "포함한다면 Dockerfile의 해당 패키지와 이 테스트의 해당 상수·메서드를 함께 삭제한다. "
                                + "아직 미흡수이면 %s를 14일 뒤로 갱신한다.",
                        packages, cves, fixed, constantName)
                .isBefore(reviewBy);
    }
}
