package com.donworry.fds.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "insider_access_event_receipts")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class InsiderAccessEventReceipt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "receipt_id")
    private Long id;

    // P1 staff_access_events.event_id 논리 참조
    @Getter
    @Column(nullable = false)
    private Long accessEventId;

    public InsiderAccessEventReceipt(Long accessEventId) {
        this.accessEventId = Objects.requireNonNull(accessEventId, "accessEventId");
    }
}
