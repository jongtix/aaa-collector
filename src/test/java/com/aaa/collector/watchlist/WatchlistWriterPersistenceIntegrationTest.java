package com.aaa.collector.watchlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.aaa.collector.market.indicator.MarketIndicatorLastSuccessRepository;
import com.aaa.collector.observability.BackfillDensityRepository;
import com.aaa.collector.observability.BatchLastLoadRepository;
import com.aaa.collector.observability.CoverageRatioRepository;
import com.aaa.collector.stock.Stock;
import com.aaa.collector.stock.StockListService;
import com.aaa.collector.stock.StockRepository;
import com.aaa.collector.stock.enums.AssetType;
import com.aaa.collector.stock.enums.ListingStatus;
import com.aaa.collector.stock.enums.Market;
import com.aaa.collector.support.RootFixtureCleaner;
import com.aaa.collector.support.SharedMySqlContainer;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * WatchlistWriter 비트랜잭션 영속성 통합 테스트 (SPEC-COLLECTOR-WLSYNC-009 M1).
 *
 * <p>클래스 레벨 {@code @Transactional}을 의도적으로 두지 않는다 — 이 테스트의 목적 자체가 프로덕션과 동일한 비트랜잭션 배치 스레드 조건에서 {@code
 * WatchlistWriter.upsertAll}이 실제 COMMIT을 일으키는지 검증하는 것이다. 테스트 트랜잭션이 감싸면 {@code loadExisting}이 로드한
 * 엔티티가 테스트 트랜잭션에 합류해 managed 상태가 되어 위양성이 재현된다({@code WatchlistWriterIntegrationTest}가 그 위양성 사례였다 —
 * 본 클래스가 대체한다).
 *
 * <p>각 검증은 {@code upsertAll} 호출이 반환된 뒤(직전 트랜잭션이 이미 커밋·종료된 시점) {@code stockRepository.findById}로
 * 재조회한다 — 재조회 자체가 새 트랜잭션·새 영속성 컨텍스트를 여는 JPA 리포지토리 호출이므로 1차 캐시 위양성 없이 fresh한 DB row를 읽는다.
 */
@SpringBootTest
@ActiveProfiles({"test", "db-integration"})
@Testcontainers
@DisplayName("WatchlistWriter 영속성 통합 테스트 — 비트랜잭션 실제 COMMIT 검증 (SPEC-COLLECTOR-WLSYNC-009)")
@Tag("integration")
class WatchlistWriterPersistenceIntegrationTest {

    @ServiceConnection // @Container 미부착 — 싱글턴 컨테이너 패턴(SharedMySqlContainer 참조). 생명주기는
    // SharedMySqlContainer의 static 블록이 소유하며, 각 클래스가 @Container로 재선언하면 클래스 종료 시
    // 공유 컨테이너가 죽는다.
    static final MySQLContainer<?> MYSQL = SharedMySqlContainer.MYSQL;

    @MockitoBean
    @SuppressWarnings("unused")
    private StringRedisTemplate redisTemplate;

    @MockitoBean private BatchLastLoadRepository batchLastLoadRepository;
    @MockitoBean private MarketIndicatorLastSuccessRepository marketIndicatorLastSuccessRepository;
    @MockitoBean private CoverageRatioRepository coverageRatioRepository;
    @MockitoBean private BackfillDensityRepository backfillDensityRepository;
    @MockitoBean private StockListService stockListService;

    @Autowired private WatchlistWriter watchlistWriter;
    @Autowired private StockRepository stockRepository;
    @Autowired private EntityManager em;

    private final List<Long> createdStockIds = new ArrayList<>();

    @AfterEach
    void cleanUpResidualRows() {
        // collector 앱 계정에는 DELETE 권한이 없다(ADR-026) — root 커넥션으로만 정리한다. 이 테스트가
        // 생성한 symbol 범위만 스코프 한정 삭제하며 stocks 테이블 전체를 비우지 않는다.
        JdbcTemplate rootJdbcTemplate = RootFixtureCleaner.rootJdbcTemplate(MYSQL.getJdbcUrl());
        for (Long stockId : createdStockIds) {
            rootJdbcTemplate.update("DELETE FROM stocks WHERE id = ?", stockId);
        }
        createdStockIds.clear();
    }

    private Stock savedStock(
            String symbol,
            Market market,
            String nameKo,
            boolean active,
            LocalDateTime watchlistRemovedAt) {
        Stock stock =
                stockRepository.save(
                        Stock.builder()
                                .symbol(symbol)
                                .nameKo(nameKo)
                                .market(market)
                                .assetType(AssetType.STOCK)
                                .active(active)
                                .watchlistRemovedAt(watchlistRemovedAt)
                                .build());
        createdStockIds.add(stock.getId());
        return stock;
    }

    @Nested
    @DisplayName("UPDATE 경로 — 커밋 후 fresh 재조회로 반영 검증 (REQ-WLSYNC-155, 156, 158)")
    class UpdatePersistence {

        @Test
        @DisplayName("이름 변경 — 커밋 후 fresh 재조회에서 새 이름 반영 (시나리오 1)")
        void upsertAll_nameChanged_persistedAfterCommit() {
            // Arrange
            Stock stock = savedStock("005930", Market.KOSPI, "옛이름", true, null);

            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("005930", "새이름", Market.KOSPI, null)), 0);
            em.clear();

            // Assert
            Stock result = stockRepository.findById(stock.getId()).orElseThrow();
            assertThat(result.getNameKo()).isEqualTo("새이름");
        }

        @Test
        @DisplayName("watchlistRemovedAt 리셋 — 커밋 후 fresh 재조회에서 null (시나리오 2)")
        void upsertAll_watchlistRemovedAtReset_persistedAfterCommit() {
            // Arrange
            Stock stock =
                    savedStock(
                            "000660",
                            Market.KOSPI,
                            "SK하이닉스",
                            true,
                            LocalDateTime.of(2026, 1, 1, 0, 0));

            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("000660", "SK하이닉스", Market.KOSPI, null)), 0);
            em.clear();

            // Assert
            Stock result = stockRepository.findById(stock.getId()).orElseThrow();
            assertThat(result.getWatchlistRemovedAt()).isNull();
        }

        @Test
        @DisplayName("상폐 격리 — 커밋 후 fresh 재조회에서 active=false + delistedAt 설정 (시나리오 3, #39 회귀)")
        void upsertAll_delistingDetected_persistedAfterCommit() {
            // Arrange
            Stock stock = savedStock("010620", Market.KOSPI, "HD현대미포", true, null);
            StockInfo info =
                    new StockInfo(
                            AssetType.STOCK,
                            "HD Hyundai Mipo",
                            null,
                            null,
                            Market.KOSPI,
                            ListingStatus.DELISTED,
                            LocalDate.of(2025, 12, 15));

            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("010620", "HD현대미포", Market.KOSPI, info)), 0);
            em.clear();

            // Assert
            Stock result = stockRepository.findById(stock.getId()).orElseThrow();
            assertThat(result.isActive()).isFalse();
            assertThat(result.getDelistedAt()).isEqualTo(LocalDate.of(2025, 12, 15));
        }

        @Test
        @DisplayName("동일 값 재감지 — 2차 sync에도 DB row 안정, unchanged로 수렴 (시나리오 5)")
        void upsertAll_sameValueTwice_convergesToStableRow() {
            // Arrange
            Stock stock = savedStock("035420", Market.KOSPI, "NAVER", true, null);

            // Act — 1차 sync가 이름을 변경, 2차 sync는 동일 값 재관찰
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("035420", "네이버", Market.KOSPI, null)), 0);
            em.clear();
            Stock afterFirst = stockRepository.findById(stock.getId()).orElseThrow();

            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("035420", "네이버", Market.KOSPI, null)), 0);
            em.clear();
            Stock afterSecond = stockRepository.findById(stock.getId()).orElseThrow();

            // Assert — 현재 DB row가 기준선이므로 2차 sync에서 동일 변경이 재감지되지 않는다
            assertThat(afterFirst.getNameKo()).isEqualTo("네이버");
            assertThat(afterSecond.getNameKo()).isEqualTo("네이버");
        }
    }

    @Nested
    @DisplayName(
            "회귀 — 기존 INSERT 경로·동일 symbol 다른 market 제거 (시나리오 11, WatchlistWriterIntegrationTest 이관)")
    class RegressionPaths {

        @Test
        @DisplayName("신규 종목 INSERT — DB row 생성 확인")
        void upsertAll_newStock_insertedAndPersisted() {
            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("373220", "LG에너지솔루션", Market.KOSPI, null)), 0);

            // Assert
            Stock result =
                    stockRepository.findBySymbolAndMarket("373220", Market.KOSPI).orElseThrow();
            createdStockIds.add(result.getId());
            assertThat(result.getNameKo()).isEqualTo("LG에너지솔루션");
        }

        @Test
        @DisplayName("동일 symbol 다른 market 종목 — markWatchlistRemoved 커밋 후 fresh 재조회 반영")
        void upsertAll_sameSymbolDifferentMarket_watchlistRemovedAtPersisted() {
            // Arrange — DB에 ACME:NYSE 존재, 이번 sync에는 ACME:NASDAQ만 등장
            Stock nyse = savedStock("ACME", Market.NYSE, "ACME Inc", true, null);

            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("ACME", "ACME Inc", Market.NASDAQ, null)), 0);
            em.clear();

            // Assert
            Stock result = stockRepository.findById(nyse.getId()).orElseThrow();
            assertThat(result.getWatchlistRemovedAt()).isNotNull();
            stockRepository
                    .findBySymbolAndMarket("ACME", Market.NASDAQ)
                    .ifPresent(s -> createdStockIds.add(s.getId()));
        }
    }

    @Nested
    @DisplayName("markRemoved 후보 확장·상한 캡 (REQ-WLSYNC-159~162, M2)")
    class RemovalCandidateExpansion {

        @Test
        @DisplayName("관심그룹 완전 이탈 종목 — 인플로우에 전혀 등장하지 않아도 DB측 후보로 마킹됨 (시나리오 6)")
        void stockAbsentFromInflow_stillMarkedRemoved() {
            // Arrange — DB에는 있으나 이번 인플로우에는 전혀 등장하지 않는 이탈 종목
            Stock departed = savedStock("999100", Market.KOSPI, "이탈종목", true, null);

            // Act — 인플로우에는 이탈 종목과 무관한 다른 종목만 존재
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("005930", "삼성전자", Market.KOSPI, null)), 0);
            stockRepository
                    .findBySymbolAndMarket("005930", Market.KOSPI)
                    .ifPresent(s -> createdStockIds.add(s.getId()));

            // Assert
            Stock result = stockRepository.findById(departed.getId()).orElseThrow();
            assertThat(result.getWatchlistRemovedAt()).isNotNull();
        }

        @Test
        @DisplayName("당일 신규 INSERT 종목 — 같은 사이클의 제거 후보가 되지 않는다 (시나리오 7)")
        void newlyInsertedStock_notMarkedRemovedInSameCycle() {
            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("999200", "신규종목", Market.KOSPI, null)), 0);

            // Assert
            Stock result =
                    stockRepository.findBySymbolAndMarket("999200", Market.KOSPI).orElseThrow();
            createdStockIds.add(result.getId());
            assertThat(result.getWatchlistRemovedAt()).isNull();
        }

        @Test
        @DisplayName("제거 후보 상한 캡 초과 — 이번 사이클 어떤 종목도 마킹되지 않음 (시나리오 8)")
        void candidatesExceedCap_noneMarkedThisCycle() {
            // Arrange — 공유 컨테이너에 남아있는 다른 테스트의 잔여 행 수와 무관하게 캡 초과를
            // 재현하도록, 현재 기준집합 크기를 먼저 조회해 필요한 후보 수를 역산한다
            // (REQ-WLSYNC-161: cap = max(floor(base*0.05), 3); N > B*0.05/0.95를 만족하면
            // 최종 base(B+N) 기준으로도 항상 candidates(N) > cap가 보장된다).
            long preexistingBase = stockRepository.findIdsByWatchlistRemovedAtIsNull().size();
            int candidateCount = (int) Math.ceil(preexistingBase * 0.06) + 5;
            List<Long> candidateIds = new ArrayList<>();
            for (int i = 0; i < candidateCount; i++) {
                Stock candidate = savedStock("998" + i, Market.NASDAQ, "후보종목" + i, true, null);
                candidateIds.add(candidate.getId());
            }

            // Act — 인플로우에는 후보 종목들이 전혀 등장하지 않음
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("005930", "삼성전자", Market.KOSPI, null)), 0);
            stockRepository
                    .findBySymbolAndMarket("005930", Market.KOSPI)
                    .ifPresent(s -> createdStockIds.add(s.getId()));

            // Assert — all-or-nothing이므로 캡 초과 시 후보 전체가 미마킹 상태로 유지된다
            for (Long id : candidateIds) {
                Stock result = stockRepository.findById(id).orElseThrow();
                assertThat(result.getWatchlistRemovedAt()).isNull();
            }
        }
    }

    @Nested
    @DisplayName("캐시 갱신 — failedGroupCount 조건 검증 (WatchlistWriterIntegrationTest 이관)")
    class CacheUpdate {

        @Test
        @DisplayName("failedGroupCount=0 — stockListService.refreshCache() 1회 호출")
        void upsertAll_noGroupFailed_cacheIsSaved() {
            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("005930", "삼성전자", Market.KOSPI, null)), 0);
            stockRepository
                    .findBySymbolAndMarket("005930", Market.KOSPI)
                    .ifPresent(s -> createdStockIds.add(s.getId()));

            // Assert
            verify(stockListService, times(1)).refreshCache();
        }

        @Test
        @DisplayName("failedGroupCount>0 — stockListService.refreshCache() 미호출")
        void upsertAll_groupFailed_cacheIsNotSaved() {
            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("005930", "삼성전자", Market.KOSPI, null)), 1);
            stockRepository
                    .findBySymbolAndMarket("005930", Market.KOSPI)
                    .ifPresent(s -> createdStockIds.add(s.getId()));

            // Assert
            verify(stockListService, never()).refreshCache();
        }
    }

    // @MX:SPEC: SPEC-COLLECTOR-SHORTSALE-OVERSEAS-002
    @Nested
    @DisplayName("해외 상장일 INSERT/UPDATE 영속성 (REQ-SSOG-007,008, AC-07,08)")
    class OverseasListedDatePersistence {

        @Test
        @DisplayName("신규 해외 종목 INSERT — 취득한 상장일로 등록 (AC-07)")
        void newOverseasStock_insertedWithAcquiredListedDate() {
            // Arrange — 해석 단계(WatchlistStockResolver)가 이미 Yahoo 값으로 교체한 StockInfo를 전달한다
            StockInfo info =
                    new StockInfo(
                            AssetType.STOCK,
                            "Arm Holdings",
                            LocalDate.of(2023, 9, 14),
                            null,
                            Market.NASDAQ,
                            ListingStatus.NORMAL,
                            null);

            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("ARM", "Arm", Market.NASDAQ, info)), 0);

            // Assert
            Stock result =
                    stockRepository.findBySymbolAndMarket("ARM", Market.NASDAQ).orElseThrow();
            createdStockIds.add(result.getId());
            assertThat(result.getListedDate()).isEqualTo(LocalDate.of(2023, 9, 14));
        }

        @Test
        @DisplayName("기존 NULL 상장일 해외 종목 — 다음 동기화에서 채워짐 (AC-08, em.clear() fresh 재조회)")
        void existingNullListedDate_filledOnNextSync() {
            // Arrange — 상장일 미상 상태로 저장된 기존 해외 종목
            Stock stock = savedStock("SERV", Market.NASDAQ, "Serve Robotics", true, null);
            StockInfo info =
                    new StockInfo(
                            AssetType.STOCK,
                            "Serve Robotics",
                            LocalDate.of(2024, 3, 8),
                            null,
                            Market.NASDAQ,
                            ListingStatus.NORMAL,
                            null);

            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("SERV", "Serve Robotics", Market.NASDAQ, info)), 0);
            em.clear();

            // Assert — fresh 재조회(WLSYNC-009 dirty-check 회귀 가드)
            Stock result = stockRepository.findById(stock.getId()).orElseThrow();
            assertThat(result.getListedDate()).isEqualTo(LocalDate.of(2024, 3, 8));
        }
    }

    // @MX:SPEC: SPEC-COLLECTOR-SHORTSALE-OVERSEAS-002
    @Nested
    @DisplayName("운영자 오버라이드 표시 내구성 (RKLB 형상 재현, REQ-SSOG-023,030, AC-23,30)")
    class ListedDateOverridePersistence {

        @Test
        @DisplayName("표시 TRUE 종목 — 2회 연속 동기화에도 상장일 불변(RKLB 형상, AC-23)")
        void overriddenListedDate_survivesRepeatedSync() {
            // Arrange — 운영자가 2021-08-25로 오버라이드 표시한 종목(RKLB 형상)을 root JDBC로 직접 세운다.
            // 앱 코드에 오버라이드 세터가 없으므로(REQ-SSOG-030) 표시 주입은 운영 채널과 동일한 root 경로로 한다.
            Stock stock = savedStock("RKLB", Market.NASDAQ, "Rocket Lab", true, null);
            JdbcTemplate rootJdbcTemplate = RootFixtureCleaner.rootJdbcTemplate(MYSQL.getJdbcUrl());
            rootJdbcTemplate.update(
                    "UPDATE stocks SET listed_date = ?, listed_date_overridden = TRUE WHERE id = ?",
                    LocalDate.of(2021, 8, 25),
                    stock.getId());
            StockInfo info =
                    new StockInfo(
                            AssetType.STOCK,
                            "Rocket Lab",
                            LocalDate.of(2020, 11, 24), // Yahoo 취득값 — SPAC 셸(VACQ) 이력 상속, 부정확
                            null,
                            Market.NASDAQ,
                            ListingStatus.NORMAL,
                            null);
            ResolvedStock resolved = new ResolvedStock("RKLB", "Rocket Lab", Market.NASDAQ, info);

            // Act — 동기화 2회 연속 실행
            watchlistWriter.upsertAll(List.of(resolved), 0);
            em.clear();
            Stock afterFirst = stockRepository.findById(stock.getId()).orElseThrow();

            watchlistWriter.upsertAll(List.of(resolved), 0);
            em.clear();
            Stock afterSecond = stockRepository.findById(stock.getId()).orElseThrow();

            // Assert — 매 회 fresh 재조회에서 오버라이드 값 불변(WLSYNC-009 dirty-check 회귀 가드 패턴)
            assertThat(afterFirst.getListedDate()).isEqualTo(LocalDate.of(2021, 8, 25));
            assertThat(afterFirst.isListedDateOverridden()).isTrue();
            assertThat(afterSecond.getListedDate()).isEqualTo(LocalDate.of(2021, 8, 25));
            assertThat(afterSecond.isListedDateOverridden()).isTrue();
        }

        @Test
        @DisplayName("오버라이드 표시는 앱 UPDATE에 실리지 않음 — 다른 필드 변경에도 DB 표시값 불변(AC-30)")
        void overrideFlag_notMutatedByAppUpdate() {
            // Arrange
            Stock stock = savedStock("RKLB", Market.NASDAQ, "Rocket Lab", true, null);
            JdbcTemplate rootJdbcTemplate = RootFixtureCleaner.rootJdbcTemplate(MYSQL.getJdbcUrl());
            rootJdbcTemplate.update(
                    "UPDATE stocks SET listed_date = ?, listed_date_overridden = TRUE WHERE id = ?",
                    LocalDate.of(2021, 8, 25),
                    stock.getId());

            // Act — nameEn 변경으로 dirty-check UPDATE를 유발한다(오버라이드 자체와 무관한 필드)
            StockInfo info =
                    new StockInfo(
                            AssetType.STOCK,
                            "Rocket Lab USA", // 이름 변경 — UPDATE 트리거
                            LocalDate.of(2020, 11, 24),
                            null,
                            Market.NASDAQ,
                            ListingStatus.NORMAL,
                            null);
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("RKLB", "Rocket Lab", Market.NASDAQ, info)), 0);
            em.clear();

            // Assert — nameEn은 바뀌었지만(변경 발생 증거) 표시 컬럼은 root 세션에서 세운 값 그대로다.
            // updatable=false 매핑이 실제 SQL에 반영됐는지 root 재조회로 직접 확인한다(엔티티 1차 캐시 우회).
            Stock updated = stockRepository.findById(stock.getId()).orElseThrow();
            assertThat(updated.getNameEn()).isEqualTo("Rocket Lab USA");
            Boolean overriddenInDb =
                    rootJdbcTemplate.queryForObject(
                            "SELECT listed_date_overridden FROM stocks WHERE id = ?",
                            Boolean.class,
                            stock.getId());
            assertThat(overriddenInDb).isTrue();
        }
    }

    // @MX:SPEC: SPEC-COLLECTOR-SHORTSALE-OVERSEAS-004
    @Nested
    @DisplayName("티커 재사용 판정 상장일 매핑 — 운영자 전용 읽기 전용 컬럼 (REQ-SSOR-001,002, AC-01,02)")
    class TickerReuseReviewedListedDatePersistence {

        @Test
        @DisplayName("AC-01: 컬럼은 DATE·NULL 허용, 신규 종목은 NULL, root 설정값은 em.clear() 후 엔티티가 읽는다")
        void reviewedListedDate_mappedAsNullableDateReadByEntity() {
            // Arrange
            JdbcTemplate rootJdbcTemplate = RootFixtureCleaner.rootJdbcTemplate(MYSQL.getJdbcUrl());
            Map<String, Object> column =
                    rootJdbcTemplate.queryForMap(
                            "SELECT DATA_TYPE, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS"
                                    + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stocks'"
                                    + " AND COLUMN_NAME = 'ticker_reuse_reviewed_listed_date'");

            // Act — 앱 경로로 신규 해외 종목 저장 후 재조회
            Stock stock = savedStock("SERV", Market.NASDAQ, "Serve Robotics", true, null);
            em.clear();
            Stock inserted = stockRepository.findById(stock.getId()).orElseThrow();
            LocalDate insertedInDb =
                    rootJdbcTemplate.queryForObject(
                            "SELECT ticker_reuse_reviewed_listed_date FROM stocks WHERE id = ?",
                            LocalDate.class,
                            stock.getId());

            // 운영 채널과 동일한 root 경로로 판정 상장일 설정 후 fresh 재조회
            rootJdbcTemplate.update(
                    "UPDATE stocks SET ticker_reuse_reviewed_listed_date = ? WHERE id = ?",
                    LocalDate.of(2024, 3, 8),
                    stock.getId());
            em.clear();
            Stock reviewed = stockRepository.findById(stock.getId()).orElseThrow();

            // Assert
            assertThat(column.get("DATA_TYPE")).isEqualTo("date");
            assertThat(column.get("IS_NULLABLE")).isEqualTo("YES");
            assertThat(insertedInDb).isNull();
            assertThat(inserted.getTickerReuseReviewedListedDate()).isNull();
            assertThat(reviewed.getTickerReuseReviewedListedDate())
                    .isEqualTo(LocalDate.of(2024, 3, 8));
        }

        @Test
        @DisplayName("AC-02: 상장일 하향 보정·상장 상태 반영 UPDATE에도 root가 설정한 판정 상장일은 불변")
        void reviewedListedDate_notOverwrittenByAppUpdate() {
            // Arrange — root로 상장일과 판정 상장일을 같은 값으로 세운다(오버라이드 표시 없음)
            Stock stock = savedStock("SERV", Market.NASDAQ, "Serve Robotics", true, null);
            JdbcTemplate rootJdbcTemplate = RootFixtureCleaner.rootJdbcTemplate(MYSQL.getJdbcUrl());
            rootJdbcTemplate.update(
                    "UPDATE stocks SET listed_date = ?, ticker_reuse_reviewed_listed_date = ?"
                            + " WHERE id = ?",
                    LocalDate.of(2024, 3, 8),
                    LocalDate.of(2024, 3, 8),
                    stock.getId());
            StockInfo info =
                    new StockInfo(
                            AssetType.STOCK,
                            "Serve Robotics",
                            LocalDate.of(2024, 2, 1), // 하향 보정 유발
                            null,
                            Market.NASDAQ,
                            ListingStatus.HALTED, // active true → false 유발
                            null);

            // Act
            watchlistWriter.upsertAll(
                    List.of(new ResolvedStock("SERV", "Serve Robotics", Market.NASDAQ, info)), 0);
            em.clear();

            // Assert — 다른 필드는 바뀌었지만(UPDATE 발생 증거) 판정 상장일은 root 설정값 그대로다
            Stock updated = stockRepository.findById(stock.getId()).orElseThrow();
            assertThat(updated.getListedDate()).isEqualTo(LocalDate.of(2024, 2, 1));
            assertThat(updated.isActive()).isFalse();
            LocalDate reviewedInDb =
                    rootJdbcTemplate.queryForObject(
                            "SELECT ticker_reuse_reviewed_listed_date FROM stocks WHERE id = ?",
                            LocalDate.class,
                            stock.getId());
            assertThat(reviewedInDb).isEqualTo(LocalDate.of(2024, 3, 8));
            assertThat(updated.isTickerReuseReviewed()).isFalse(); // 상장일 변경 → 재개방
        }
    }
}
