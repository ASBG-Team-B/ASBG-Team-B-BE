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
    private final ConcurrentHashMap<String, Long> dedupIndex = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    private String dedupKey(String reservationId, ReservationMessage payload) {
        if (payload != null && payload.idempotencyKey() != null && !payload.idempotencyKey().isBlank()) {
            return payload.idempotencyKey();
        }
        String eventType = (payload != null && payload.eventType() != null) ? payload.eventType().name() : "UNKNOWN";
        return (reservationId != null ? reservationId : "") + "#" + eventType;
    }

    @Override
    public DlqEvent create(String reservationId, ReservationMessage payload,
                           String errorCode, String errorReason, int retryCount) {
        String key = dedupKey(reservationId, payload);
        Long existingId = dedupIndex.get(key);
        if (existingId != null) {
            DlqEvent existing = store.get(existingId);
            if (existing != null) {
                return existing;
            }
        }
        DlqEvent created = new DlqEvent(sequence.incrementAndGet(), reservationId, payload,
                errorCode, errorReason, retryCount);
        store.put(created.getDlqId(), created);
        Long winnerId = dedupIndex.putIfAbsent(key, created.getDlqId());
        if (winnerId != null && !winnerId.equals(created.getDlqId())) {
            DlqEvent winner = store.get(winnerId);
            if (winner != null) {
                store.remove(created.getDlqId());
                return winner;
            }
            dedupIndex.put(key, created.getDlqId());
        }
        return created;
    }

    @Override
    public Optional<DlqEvent> findById(long dlqId) {
        return Optional.ofNullable(store.get(dlqId));
    }

    @Override
    public Optional<DlqEvent> findExistingEvent(String reservationId, ReservationMessage payload) {
        Long existingId = dedupIndex.get(dedupKey(reservationId, payload));
        return existingId == null ? Optional.empty() : Optional.ofNullable(store.get(existingId));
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