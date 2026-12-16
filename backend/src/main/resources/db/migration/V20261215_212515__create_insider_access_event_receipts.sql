-- create_insider_access_event_receipts
-- 생성: 2026-12-15 21:25:15 KST
--
-- 규칙
-- * dev에 병합된 뒤에는 이 파일을 고치지 않는다. 바꿀 것이 있으면 새 migration을 만든다
-- * 다른 담당 테이블로 물리 FK를 걸지 않는다 (AGENTS.md 4절)
-- * 한 migration은 하나의 배포 가능한 스키마 전환만 담는다

-- P2 처리 기록. P1 staff_access_events.event_id는 논리 참조다.
CREATE TABLE insider_access_event_receipts
(
    receipt_id      BIGINT NOT NULL AUTO_INCREMENT,
    access_event_id BIGINT NOT NULL,
    PRIMARY KEY (receipt_id),
    CONSTRAINT uk_insider_access_event_receipts_access_event_id UNIQUE (access_event_id)
);
