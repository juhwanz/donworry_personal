package com.donworry.fds.repository;

import com.donworry.fds.entity.InsiderAccessEventReceipt;
import org.springframework.data.repository.Repository;

public interface InsiderAccessEventReceiptRepository extends Repository<InsiderAccessEventReceipt, Long> {

    boolean existsByAccessEventId(Long accessEventId);

    InsiderAccessEventReceipt save(InsiderAccessEventReceipt receipt);
}
