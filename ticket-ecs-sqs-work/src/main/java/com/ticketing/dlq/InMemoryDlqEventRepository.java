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
    private final Map<Long, Long> eventEpochById = new HashMap<>();
    private final Map<String, Long> rolledBackEventByEpochKey = new HashMap<>();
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

    private String scopedKey(long epoch, String reservationId, ReservationMessage payload) {
        return epoch + ":" + baseKey(reservationId, payload);
    }

    private boolean isReusableEvent(DlqEvent event, long epoch) {
        if (event == null || event.getStatus() == DlqStatus.REDRIVEN) {
            return false;
        }
        Long createdEpoch = eventEpochById.get(event.getDlqId());
        return createdEpoch != null && createdEpoch == epoch;
    }

    private Optional<DlqEvent> resolveReusableEvent(long epoch, String reservationId, ReservationMessage payload) {
        String key = scopedKey(epoch, reservationId, payload);

        Long rolledBackId = rolledBackEventByEpochKey.get(key);
        if (rolledBackId != null) {
            DlqEvent rolledBack = store.get(rolledBackId);
            if (rolledBack != null && rolledBack.getStatus() != DlqStatus.REDRIVEN) {
                return Optional.of(rolledBack);
            }
        }

        Long indexedId = dedupIndex.get(key);
        if (indexedId != null) {
            DlqEvent existing = store.get(indexedId);
            if (isReusableEvent(existing, epoch)) {
                return Optional.of(existing);
            }
        }

        return Optional.empty();
    }

    @Override
    public synchronized DlqEvent create(String reservationId, ReservationMessage payload,
                                        String errorCode, String errorReason, int retryCount) {
        long epoch = currentEpoch(reservationId);
        Optional<DlqEvent> reusable = resolveReusableEvent(epoch, reservationId, payload);
        if (reusable.isPresent()) {
            return reusable.get();
        }

        DlqEvent created = new DlqEvent(sequence.incrementAndGet(), reservationId, payload,
                errorCode, errorReason, retryCount);
        store.put(created.getDlqId(), created);
        eventEpochById.put(created.getDlqId(), epoch);
        dedupIndex.put(scopedKey(epoch, reservationId, payload), created.getDlqId());
        return created;
    }

    @Override
    public synchronized Optional<DlqEvent> findById(long dlqId) {
        return Optional.ofNullable(store.get(dlqId));
    }

    @Override
    public synchronized Optional<DlqEvent> findExistingEvent(String reservationId, ReservationMessage payload) {
        long epoch = currentEpoch(reservationId);
        return resolveReusableEvent(epoch, reservationId, payload);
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
            long epoch = currentEpoch(reservationId);
            String key = scopedKey(epoch, reservationId, event.getPayload());
            if (expected == DlqStatus.QUARANTINED && next == DlqStatus.REDRIVING) {
                rolledBackEventByEpochKey.remove(key);
                retryEpochByReservation.put(reservationId, epoch + 1L);
            } else if (expected == DlqStatus.REDRIVING && next == DlqStatus.QUARANTINED) {
                rolledBackEventByEpochKey.put(key, dlqId);
            } else if (next == DlqStatus.REDRIVEN) {
                rolledBackEventByEpochKey.remove(key);
            }
        }
        return true;
    }
}