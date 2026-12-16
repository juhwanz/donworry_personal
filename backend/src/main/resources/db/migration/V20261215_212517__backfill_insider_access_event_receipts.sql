-- backfill_insider_access_event_receipts
-- 생성: 2026-12-15 21:25:17 KST
--
-- 규칙
-- * dev에 병합된 뒤에는 이 파일을 고치지 않는다. 바꿀 것이 있으면 새 migration을 만든다
-- * 다른 담당 테이블로 물리 FK를 걸지 않는다 (AGENTS.md 4절)
-- * 한 migration은 하나의 배포 가능한 스키마 전환만 담는다

-- 기존 장부에서 FDS 리스너의 완료가 확인되는 이벤트만 처리 기록으로 옮긴다.
INSERT INTO insider_access_event_receipts (access_event_id)
SELECT DISTINCT CAST(JSON_VALUE(SERIALIZED_EVENT, '$.eventId') AS SIGNED)
FROM EVENT_PUBLICATION
WHERE COMPLETION_DATE IS NOT NULL
  AND EVENT_TYPE = 'com.donworry.identity.api.StaffAccessRecorded'
  AND LISTENER_ID = 'com.donworry.fds.listener.StaffAccessRecordedListener.on(com.donworry.identity.api.StaffAccessRecorded)'
  AND JSON_VALUE(SERIALIZED_EVENT, '$.eventId') REGEXP '^[1-9][0-9]{0,18}$'
ON DUPLICATE KEY UPDATE access_event_id = VALUES(access_event_id);
