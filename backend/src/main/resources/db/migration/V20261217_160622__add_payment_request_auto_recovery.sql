-- add_payment_request_auto_recovery
-- 생성: 2026-12-17 16:06:22 KST
--
-- 규칙
-- * dev에 병합된 뒤에는 이 파일을 고치지 않는다. 바꿀 것이 있으면 새 migration을 만든다
-- * 다른 담당 테이블로 물리 FK를 걸지 않는다 (AGENTS.md 4절)
-- * 한 migration은 하나의 배포 가능한 스키마 전환만 담는다

ALTER TABLE payment_requests
    ADD COLUMN auto_recovery_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN auto_recovery_next_attempt_at DATETIME(6) NULL,
    ADD CONSTRAINT chk_payment_requests_auto_recovery CHECK (
        auto_recovery_attempts >= 0
        AND (auto_recovery_attempts > 0 OR auto_recovery_next_attempt_at IS NULL)
    ),
    ADD INDEX idx_payment_requests_auto_recovery (processing_stage, created_at, request_id);
