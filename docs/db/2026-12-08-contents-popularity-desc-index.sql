-- contents 인기순 인덱스를 내림차순으로 바꾼다 (MySQL 8 이상).
--
-- 목록 기본 정렬이 popularity_score DESC, name, id 인데 옛 인덱스 idx_contents_type_popularity는 전부 ASC라서
-- 방향이 섞인 정렬을 인덱스로 못 하고 매 페이지 관광지 전체를 읽어 filesort 했다.
--
-- 반영 방법
-- 1) 새 인덱스: 운영은 ddl-auto=update(JPA_DDL_AUTO 기본값)라서 배포 후 서버가 뜰 때 Hibernate가
--    idx_contents_type_popularity_desc를 이름으로 찾고 없으면 만든다. 아래 CREATE는 배포 전에 미리 만들거나
--    ddl-auto를 update가 아닌 값으로 돌릴 때만 쓴다. (이미 있으면 Duplicate key name 오류가 나니 건너뛴다)
-- 2) 옛 인덱스: Hibernate update는 인덱스를 지우지 않는다. 엔티티에서 빠진 옛 인덱스는 손으로 지운다.
--    새 인덱스가 생긴 것을 확인한 뒤에 실행한다.
--
-- 둘 다 InnoDB 온라인 DDL(INPLACE, 잠금 없음)이라 읽기·쓰기를 막지 않는다.

-- 확인
SHOW INDEX FROM contents WHERE Key_name LIKE 'idx_contents_type_popularity%';

-- 1) (필요할 때만) 새 인덱스
CREATE INDEX idx_contents_type_popularity_desc
    ON contents (content_type, is_deleted, popularity_score DESC, name, id)
    ALGORITHM = INPLACE LOCK = NONE;

-- 2) 옛 인덱스 삭제
ALTER TABLE contents DROP INDEX idx_contents_type_popularity, ALGORITHM = INPLACE, LOCK = NONE;
