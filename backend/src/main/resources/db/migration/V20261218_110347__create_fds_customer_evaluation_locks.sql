-- create_fds_customer_evaluation_locks
-- 생성: 2026-12-18 11:03:47 KST
--
-- 규칙
-- * dev에 병합된 뒤에는 이 파일을 고치지 않는다. 바꿀 것이 있으면 새 migration을 만든다
-- * 다른 담당 테이블로 물리 FK를 걸지 않는다 (AGENTS.md 4절)
-- * 한 migration은 하나의 배포 가능한 스키마 전환만 담는다

-- 최초 평가와 재평가가 같은 가맹점 · 고객의 평가 이력을 순차적으로 읽고 저장하도록 한다.
CREATE TABLE fds_customer_evaluation_locks
(
    lock_id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT NOT NULL,
    customer_ref VARCHAR(100) COLLATE utf8mb4_bin NOT NULL,
    PRIMARY KEY (lock_id),
    CONSTRAINT uk_fds_customer_evaluation_locks_customer UNIQUE (merchant_id, customer_ref)
);
