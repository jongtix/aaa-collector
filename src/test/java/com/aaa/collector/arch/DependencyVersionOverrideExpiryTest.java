package com.aaa.collector.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code gradle/libs.versions.toml}의 {@code tomcat} 버전 덮어쓰기(2026-12-22, Trivy CRITICAL 대응)가 방치되지
 * 않도록 강제하는 만료 게이트.
 *
 * <p>Spring Boot BOM이 관리하는 tomcat-embed-core 11.0.27(CVE-2026-118028, 수정 11.0.29)에 걸려 {@code
 * build.gradle.kts}가 {@code extra["tomcat.version"]}으로 카탈로그 값을 소비한다. 이 덮어쓰기는 Boot의 다음 패치 릴리스가 같은 버전
 * 이상을 흡수하면 불필요해지는데, 그 시점을 누구도 능동적으로 알려주지 않으므로 방치되면 영구 고착된다. 이 테스트는 기한 이후 {@code ./gradlew check}를
 * 실제로 실패시켜 CI에서 검토를 강제한다.
 *
 * <p><b>만료 시 조치</b>: Spring Boot 최신판이 tomcat ≥ 11.0.29를 관리하는지 확인한다. 흡수했다면 카탈로그의 tomcat 항목, {@code
 * build.gradle.kts}의 덮어쓰기 줄, 이 클래스를 함께 삭제한다. 아직 미흡수라면 기한을 새 날짜로 갱신한다.
 */
class DependencyVersionOverrideExpiryTest {

    private static final LocalDate TOMCAT_REVIEW_BY = LocalDate.of(2027, 1, 21);

    @Test
    @DisplayName("tomcat 버전 덮어쓰기 검토 기한이 지나지 않아야 한다")
    void tomcatVersionOverrideMustBeReviewedBeforeExpiry() {
        assertThat(LocalDate.now())
                .as(
                        "gradle/libs.versions.toml의 tomcat 버전 덮어쓰기(CVE-2026-118028 대응) 검토 기한이 "
                                + "지났다. Spring Boot 최신판이 tomcat-embed-core ≥ 11.0.29를 관리하는지 확인하고, "
                                + "흡수했다면 카탈로그의 tomcat 항목, build.gradle.kts의 덮어쓰기 줄, 이 클래스를 함께 "
                                + "삭제한다. 아직 미흡수이면 TOMCAT_REVIEW_BY를 갱신한다.")
                .isBefore(TOMCAT_REVIEW_BY);
    }
}
