package com.donworry.identity.repository;

import com.donworry.identity.entity.UserPermission;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

// 권한은 계정 단위로 deleteByUserId 후 다시 넣어 바꾼다. 한 건씩 지우는 기본 delete 계열은 열지 않는다
public interface UserPermissionRepository extends Repository<UserPermission, Long> {
    UserPermission save(UserPermission permission);

    void flush();

    @Query("SELECT p.permissionCode FROM UserPermission p WHERE p.userId = :userId ORDER BY p.permissionCode")
    List<String> findPermissionCodesByUserId(Long userId);

    List<UserPermission> findByUserIdInOrderByPermissionCode(Collection<Long> userIds);

    void deleteByUserId(Long userId);
}
