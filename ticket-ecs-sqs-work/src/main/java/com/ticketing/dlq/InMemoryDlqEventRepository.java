package com.ticketing.dlq;

import com.ticketing.messaging.ReservationMessage;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Repository;

@Repository
public class InMemoryDlqEventRepository implements DlqEventRepository {

    private final Map<Long, DlqEvent> store = new HashMap<>();
    private final Map<String, Long> dedupIndex = new HashMap<>();
    private final Map<String, Long> retryEpochByReservation = new HashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    private long currentEpoch(String reservationId) {
        if (reservationId == null || reservationId.isBlank()) {
            return 0L;
        }
        return retryEpochByReservation.getOrDefault(reservationId, 0L);
    }

    private String baseKey(String reservationId, ReservationMessage payload) {
        if (payload != null && payload.idempotencyKey() != null && !payload.idempotencyKey().isBlank()) {
            return payload.idempotencyKey();
        }
        String eventType = (payload != null && payload.eventType() != null) ? payload.eventType().name() : "UNKNOWN";
        return (reservationId != null ? reservationId : "") + "#" + eventType;
    }

    private String scopedDedupKey(String reservationId, ReservationMessage payload) {
        return currentEpoch(reservationId) + ":" + baseKey(reservationId, payload);
    }

    private boolean isReusableInSameEpoch(DlqEvent event) {
        return event != null && event.getStatus() != DlqStatus.REDRIVEN;
    }

    @Override
    public synchronized DlqEvent create(String reservationId, ReservationMessage payload,
                                        String errorCode, String errorReason, int retryCount) {
        String key = scopedDedupKey(reservationId, payload);
        Long existingId = dedupIndex.get(key);
        if (existingId != null) {
            DlqEvent existing = store.get(existingId);
            if (isReusableInSameEpoch(existing)) {
                return existing;
            }
        }
        DlqEvent created = new DlqEvent(sequence.incrementAndGet(), reservationId, payload,
                errorCode, errorReason, retryCount);
        store.put(created.getDlqId(), created);
        dedupIndex.put(key, created.getDlqId());
        return created;
    }

    @Override
    public synchronized Optional<DlqEvent> findById(long dlqId) {
        return Optional.ofNullable(store.get(dlqId));
    }

    @Override
    public synchronized Optional<DlqEvent> findExistingEvent(String reservationId, ReservationMessage payload) {
        Long existingId = dedupIndex.get(scopedDedupKey(reservationId, payload));
        if (existingId == null) {
            return Optional.empty();
        }
        DlqEvent existing = store.get(existingId);
        return isReusableInSameEpoch(existing) ? Optional.of(existing) : Optional.empty();
    }

    @Override
    public synchronized List<DlqEvent> findByStatus(DlqStatus status) {
        return store.values().stream()
                .filter(e -> e.getStatus() == status)
                .sorted(Comparator.comparingLong(DlqEvent::getDlqId))
                .toList();
    }

    @Override
    public synchronized boolean transition(long dlqId, DlqStatus expected, DlqStatus next, String handledBy) {
        DlqEvent event = store.get(dlqId);
        if (event == null || event.getStatus() != expected) {
            return false;
        }
        event.changeTo(next, handledBy);
        String reservationId = event.getReservationId();
        if (reservationId != null && !reservationId.isBlank()) {
            if (expected == DlqStatus.QUARANTINED && next == DlqStatus.REDRIVING) {
                retryEpochByReservation.put(reservationId, currentEpoch(reservationId) + 1L);
            } else if (expected == DlqStatus.REDRIVING && next == DlqStatus.QUARANTINED) {
                long prev = currentEpoch(reservationId);
                retryEpochByReservation.put(reservationId, Math.max(0L, prev - 1L));
            }
        }
        return true;
    }
}