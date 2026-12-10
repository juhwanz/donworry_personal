package com.donworry.identity.onboarding.repository;

import com.donworry.identity.onboarding.entity.ApplicationMailDelivery;
import com.donworry.identity.onboarding.entity.ApplicationMailKind;
import com.donworry.identity.onboarding.entity.ApplicationMailStatus;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

// 발송 기록은 신청 보관 기간이 끝날 때 deleteForApplication으로만 지운다. 기본 delete 계열은 열지 않는다
public interface ApplicationMailDeliveryRepository extends Repository<ApplicationMailDelivery, Long> {
    ApplicationMailDelivery saveAndFlush(ApplicationMailDelivery delivery);

    Optional<ApplicationMailDelivery> findById(Long id);

    List<ApplicationMailDelivery> findAll();

    long count();

    Optional<ApplicationMailDelivery> findFirstByApplicationIdAndKindOrderByDeliveryIdDesc(
            Long id, ApplicationMailKind kind);

    List<ApplicationMailDelivery> findByApplicationIdAndKindOrderByDeliveryIdDesc(Long id, ApplicationMailKind kind);

    Page<ApplicationMailDelivery> findByApplicationId(Long id, Pageable pageable);

    @Query(
            "select d from ApplicationMailDelivery d where d.applicationId in :ids and d.deliveryId = (select max(x.deliveryId) from ApplicationMailDelivery x where x.applicationId=d.applicationId and x.kind=d.kind)")
    List<ApplicationMailDelivery> findLatestForApplications(Collection<Long> ids);

    @Modifying
    @Query(
            "update ApplicationMailDelivery d set d.status=:status, d.failureCode=:failure, d.completedAt=:now where d.deliveryId=:id and d.status=com.donworry.identity.onboarding.entity.ApplicationMailStatus.PENDING")
    int completePending(Long id, ApplicationMailStatus status, String failure, LocalDateTime now);

    @Modifying
    @Query("delete from ApplicationMailDelivery d where d.applicationId=:id")
    int deleteForApplication(Long id);
}
