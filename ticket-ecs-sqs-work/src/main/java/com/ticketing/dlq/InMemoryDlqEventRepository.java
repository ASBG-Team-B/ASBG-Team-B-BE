package com.ticketing.dlq;

import com.ticketing.messaging.ReservationMessage;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Repository;

@Repository
public class InMemoryDlqEventRepository implements DlqEventRepository {

    private final ConcurrentHashMap<Long, DlqEvent> store = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    @Override
    public DlqEvent create(String reservationId, ReservationMessage payload,
                           String errorCode, String errorReason, int retryCount) {
        DlqEvent e = new DlqEvent(sequence.incrementAndGet(), reservationId, payload,
                errorCode, errorReason, retryCount);
        store.put(e.getDlqId(), e);
        return e;
    }

    @Override
    public Optional<DlqEvent> findById(long dlqId) {
        return Optional.ofNullable(store.get(dlqId));
    }

    @Override
    public List<DlqEvent> findByStatus(DlqStatus status) {
        return store.values().stream()
                .filter(e -> e.getStatus() == status)
                .sorted(Comparator.comparingLong(DlqEvent::getDlqId))
                .toList();
    }

    @Override
    public boolean transition(long dlqId, DlqStatus expected, DlqStatus next, String handledBy) {
        boolean[] changed = {false};
        store.computeIfPresent(dlqId, (k, v) -> {
            if (v.getStatus() == expected) {
                v.changeTo(next, handledBy);
                changed[0] = true;
            }
            return v;
        });
        return changed[0];
    }
}