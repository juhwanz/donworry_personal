package com.donworry.identity.repository;

import com.donworry.identity.entity.Merchant;
import com.donworry.identity.entity.MerchantStatus;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

// 결제·정산 기록이 가맹점 ID를 가리키므로 ID 기반 삭제 메서드를 열지 않고 필요한 메서드만 선언한다.
// 조건 검색은 JpaSpecificationExecutor를 상속하지 않고 findAll(Specification, Pageable)만 선언한다. 상속하면 delete(Specification)도 열린다.
public interface MerchantRepository extends Repository<Merchant, Long> {
    Page<Merchant> findAll(Specification<Merchant> spec, Pageable pageable);

    Optional<Merchant> findById(Long merchantId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM Merchant m WHERE m.merchantId = :merchantId")
    Optional<Merchant> lockById(@Param("merchantId") Long merchantId);

    Optional<Merchant> findByMerchantCode(String merchantCode);

    Merchant saveAndFlush(Merchant merchant);

    List<Merchant> findByBusinessRegistrationNumber(String businessRegistrationNumber);

    boolean existsByMerchantCode(String merchantCode);

    List<Merchant> findByMerchantIdIn(Collection<Long> merchantIds);

    List<Merchant> findAllByOrderByMerchantIdAsc();

    List<Merchant> findByStatusAndDisplayNameContainingIgnoreCaseOrderByMerchantId(
            MerchantStatus status, String keyword, Pageable pageable);
}
