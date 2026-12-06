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
    private final Map<Long, Long> rollbackEpochById = new HashMap<>();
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

    private String scopedDedupKey(long epoch, String reservationId, ReservationMessage payload) {
        return epoch + ":" + baseKey(reservationId, payload);
    }

    private boolean isEligibleForEpoch(DlqEvent event, long targetEpoch) {
        if (event == null || event.getStatus() == DlqStatus.REDRIVEN) {
            return false;
        }
        long id = event.getDlqId();
        Long restoredEpoch = rollbackEpochById.get(id);
        if (restoredEpoch != null) {
            return restoredEpoch == targetEpoch;
        }
        Long createdEpoch = eventEpochById.get(id);
        return createdEpoch != null && createdEpoch == targetEpoch;
    }

    private Optional<DlqEvent> resolveReusableEvent(long epoch, String reservationId, ReservationMessage payload) {
        String key = scopedDedupKey(epoch, reservationId, payload);
        Long existingId = dedupIndex.get(key);
        if (existingId != null) {
            DlqEvent existing = store.get(existingId);
            if (isEligibleForEpoch(existing, epoch)) {
                return Optional.of(existing);
            }
        }

        // 롤백 복원으로 현재 epoch에 매핑된 기존 이벤트가 있는지 확인
        for (Map.Entry<Long, Long> entry : rollbackEpochById.entrySet()) {
            if (entry.getValue() != null && entry.getValue() == epoch) {
                DlqEvent candidate = store.get(entry.getKey());
                if (candidate != null
                        && candidate.getStatus() != DlqStatus.REDRIVEN
                        && baseKey(candidate.getReservationId(), candidate.getPayload()).equals(baseKey(reservationId, payload))) {
                    return Optional.of(candidate);
                }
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
        dedupIndex.putIfAbsent(scopedDedupKey(epoch, reservationId, payload), created.getDlqId());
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
            if (expected == DlqStatus.QUARANTINED && next == DlqStatus.REDRIVING) {
                rollbackEpochById.remove(dlqId);
                retryEpochByReservation.put(reservationId, currentEpoch(reservationId) + 1L);
            } else if (expected == DlqStatus.REDRIVING && next == DlqStatus.QUARANTINED) {
                long epochAfterIncrement = currentEpoch(reservationId);
                long previousEpoch = Math.max(0L, epochAfterIncrement - 1L);
                rollbackEpochById.put(dlqId, previousEpoch);
            } else if (next == DlqStatus.REDRIVEN) {
                rollbackEpochById.remove(dlqId);
            }
        }
        return true;
    }
}