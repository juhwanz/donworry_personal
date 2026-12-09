# 공부 노트

이 프로젝트 코드를 다시 읽으며 "왜 이렇게 짰는지"를 정리한 노트다.
설계 결정의 정본은 [ADR](../decisions/README.md)이고, 이 폴더는 그 결정이 코드에서 어떻게 보이는지 설명한다.

| 노트 | 한 줄 요약 |
| --- | --- |
| [Repository와 JpaRepository](repository-vs-jparepository.md) | 기록 테이블은 빈 `Repository`를 상속해 `delete`를 컴파일 단계에서 막는다 |
