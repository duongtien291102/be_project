package com.hotel.backend.services.saga;

import com.hotel.backend.repositories.BookingRepository;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingPriorityQueueService {

    public static final Set<String> LOYAL_HISTORY_STATUSES = Set.of(
            "Chờ check-in",
            "Đã check-in",
            "Đã hoàn thành"
    );

    private static final Comparator<QueueTicket> PRIORITY_COMPARATOR = Comparator
            .comparingDouble(QueueTicket::serverTotalAmount).reversed()
            .thenComparing(Comparator.comparingLong(QueueTicket::loyalHistoryCount).reversed())
            .thenComparingLong(QueueTicket::arrivalSeq);

    private final BookingRepository bookingRepository;

    @Value("${app.booking.queue-window-ms:1500}")
    private long queueWindowMs;

    private final ConcurrentHashMap<String, RoomQueueBucket> roomQueues = new ConcurrentHashMap<>();
    private final AtomicLong sequenceGenerator = new AtomicLong(0L);
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "booking-priority-queue");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }

    public long countLoyalBookings(String userId) {
        if (userId == null || userId.isBlank()) {
            return 0L;
        }
        return bookingRepository.countByUserIdAndStatusIn(userId, LOYAL_HISTORY_STATUSES);
    }

    public QueueDecision awaitTurn(
            String roomId,
            LocalDate checkIn,
            LocalDate checkOut,
            String userId,
            double serverTotalAmount,
            boolean bypassQueue) {
        if (bypassQueue || queueWindowMs <= 0 || roomId == null || roomId.isBlank()) {
            return QueueDecision.proceed(1, 0L);
        }

        long seq = sequenceGenerator.incrementAndGet();
        QueueTicket ticket = new QueueTicket(
                roomId.trim(),
                checkIn,
                checkOut,
                userId,
                serverTotalAmount,
                0L,
                seq,
                new CompletableFuture<>()
        );

        RoomQueueBucket bucket = roomQueues.computeIfAbsent(ticket.roomId(), ignored -> new RoomQueueBucket());
        boolean shouldSchedule = false;
        synchronized (bucket) {
            bucket.pendingTickets.add(ticket);
            if (!bucket.scheduled) {
                bucket.scheduled = true;
                shouldSchedule = true;
            }
        }

        if (shouldSchedule) {
            scheduler.schedule(() -> resolveBucket(ticket.roomId(), bucket), queueWindowMs, TimeUnit.MILLISECONDS);
        }

        long waitTimeoutMs = queueWindowMs + 10_000L;
        try {
            return ticket.decisionFuture().get(waitTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Yêu cầu đặt phòng bị gián đoạn trong hàng đợi xử lý.", ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new IllegalStateException("Hết thời gian chờ hàng đợi đặt phòng, vui lòng thử lại.", ex);
        }
    }

    void resolveBucket(String roomId, RoomQueueBucket bucket) {
        List<QueueTicket> batch;
        synchronized (bucket) {
            if (bucket.pendingTickets.isEmpty()) {
                bucket.scheduled = false;
                roomQueues.remove(roomId, bucket);
                return;
            }
            batch = new ArrayList<>(bucket.pendingTickets);
            bucket.pendingTickets.clear();
            bucket.scheduled = false;
        }

        if (batch.size() == 1) {
            QueueTicket sole = batch.get(0);
            sole.decisionFuture().complete(QueueDecision.proceed(1, 0L));
            cleanupBucketIfEmpty(roomId, bucket);
            return;
        }

        List<QueueTicket> scoredBatch = new ArrayList<>(batch.size());
        for (QueueTicket t : batch) {
            long loyalCount = countLoyalBookings(t.userId());
            scoredBatch.add(new QueueTicket(
                    t.roomId(),
                    t.checkIn(),
                    t.checkOut(),
                    t.userId(),
                    t.serverTotalAmount(),
                    loyalCount,
                    t.arrivalSeq(),
                    t.decisionFuture()));
        }

        scoredBatch.sort(PRIORITY_COMPARATOR);

        List<QueueTicket> accepted = new ArrayList<>();
        for (QueueTicket candidate : scoredBatch) {
            QueueTicket conflictingWinner = findFirstOverlap(accepted, candidate);
            if (conflictingWinner == null) {
                accepted.add(candidate);
                candidate.decisionFuture().complete(
                        QueueDecision.proceed(batch.size(), candidate.loyalHistoryCount()));
            } else {
                List<String> overlapDates = computeOverlapDates(
                        candidate.checkIn(), candidate.checkOut(),
                        conflictingWinner.checkIn(), conflictingWinner.checkOut());
                String reason = buildRejectionReason(roomId, conflictingWinner, candidate);
                candidate.decisionFuture().complete(
                        QueueDecision.rejected(reason, overlapDates, batch.size(), candidate.loyalHistoryCount()));
            }
        }

        log.info("Resolved booking queue for room {}: batchSize={}, accepted={}, rejected={}",
                roomId, batch.size(), accepted.size(), batch.size() - accepted.size());
        cleanupBucketIfEmpty(roomId, bucket);
    }

    private void cleanupBucketIfEmpty(String roomId, RoomQueueBucket bucket) {
        synchronized (bucket) {
            if (!bucket.scheduled && bucket.pendingTickets.isEmpty()) {
                roomQueues.remove(roomId, bucket);
            }
        }
    }

    private static QueueTicket findFirstOverlap(List<QueueTicket> accepted, QueueTicket candidate) {
        for (QueueTicket winner : accepted) {
            if (rangesOverlap(winner.checkIn(), winner.checkOut(), candidate.checkIn(), candidate.checkOut())) {
                return winner;
            }
        }
        return null;
    }

    private static boolean rangesOverlap(LocalDate aStart, LocalDate aEnd, LocalDate bStart, LocalDate bEnd) {
        return aStart.isBefore(bEnd) && aEnd.isAfter(bStart);
    }

    private static List<String> computeOverlapDates(
            LocalDate aStart, LocalDate aEnd, LocalDate bStart, LocalDate bEnd) {
        LocalDate start = aStart.isAfter(bStart) ? aStart : bStart;
        LocalDate end = aEnd.isBefore(bEnd) ? aEnd : bEnd;
        List<String> dates = new ArrayList<>();
        for (LocalDate cur = start; cur.isBefore(end); cur = cur.plusDays(1)) {
            dates.add(cur.toString());
        }
        if (dates.isEmpty()) {
            dates.add(start.toString());
        }
        return dates;
    }

    private static String buildRejectionReason(String roomId, QueueTicket winner, QueueTicket loser) {
        if (Double.compare(winner.serverTotalAmount(), loser.serverTotalAmount()) > 0) {
            return "Phòng " + roomId + " đang có nhiều khách đặt cùng lúc. Hệ thống đã ưu tiên đơn có tổng giá trị cao hơn.";
        }
        if (winner.loyalHistoryCount() > loser.loyalHistoryCount()) {
            return "Phòng " + roomId + " đang có nhiều khách đặt cùng lúc với cùng mức giá. Hệ thống đã ưu tiên khách hàng thân quen có lịch sử đặt phòng nhiều hơn.";
        }
        return "Phòng " + roomId + " đang có nhiều khách đặt cùng lúc. Hệ thống đã ưu tiên đơn gửi yêu cầu trước.";
    }

    static final class RoomQueueBucket {
        final List<QueueTicket> pendingTickets = new ArrayList<>();
        boolean scheduled = false;
    }

    private record QueueTicket(
            String roomId,
            LocalDate checkIn,
            LocalDate checkOut,
            String userId,
            double serverTotalAmount,
            long loyalHistoryCount,
            long arrivalSeq,
            CompletableFuture<QueueDecision> decisionFuture
    ) {}

    public record QueueDecision(
            boolean allowed,
            String rejectionMessage,
            List<String> conflictDates,
            int batchSize,
            long loyalHistoryCount
    ) {
        public static QueueDecision proceed(int batchSize, long loyalHistoryCount) {
            return new QueueDecision(true, null, List.of(), batchSize, loyalHistoryCount);
        }

        public static QueueDecision rejected(
                String rejectionMessage, List<String> conflictDates, int batchSize, long loyalHistoryCount) {
            return new QueueDecision(false, rejectionMessage, conflictDates, batchSize, loyalHistoryCount);
        }
    }
}
