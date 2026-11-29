package com.ticketing.dlq;

import org.springframework.data.jpa.repository.JpaRepository;

public interface DlqEventRepository extends JpaRepository<DlqEvent, Long> {
}
