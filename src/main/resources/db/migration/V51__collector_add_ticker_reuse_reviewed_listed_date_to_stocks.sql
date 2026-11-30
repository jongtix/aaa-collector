-- ROLLBACK_SAFE: true
-- 이유: 기본값 없는 nullable 컬럼 추가(ADD COLUMN ... DATE NULL). 기존 행은 전부 NULL(미판정)로 채워지므로 데이터 손실이
--       없고, 구버전 앱(엔티티가 이 컬럼을 미매핑)은 ddl-auto=validate 대상이 아닌 신규 컬럼을 무시하므로 롤백 시에도
--       앱-스키마 정합이 유지된다. 판정 상장일은 운영자 root UPDATE ... SET <컬럼> = NULL로 해제된다.
--
-- SPEC-COLLECTOR-SHORTSALE-OVERSEAS-004 (T1, REQ-SSOR-001):
-- 운영자가 CIK 런북으로 티커 재사용 신원 판정을 마친 시점의 listed_date 값을 기록하는 컬럼을 stocks에 추가한다.
-- NULL은 미판정이다. 값은 운영자만 root SQL로 설정하며 애플리케이션은 쓰지 않는다. 이 마이그레이션은 스키마만
-- 변경하며, 엔티티 매핑·판정 규칙·카운터 분기는 별도 커밋(T2~T4)에서 다룬다.
ALTER TABLE stocks
    ADD COLUMN ticker_reuse_reviewed_listed_date DATE NULL
        COMMENT '운영자 CIK 판정 당시 listed_date. NULL=미판정. 운영자 전용 (SPEC-COLLECTOR-SHORTSALE-OVERSEAS-004)';
