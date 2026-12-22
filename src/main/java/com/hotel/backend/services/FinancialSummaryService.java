package com.hotel.backend.services;

import com.hotel.backend.dto.FinancialSummaryDto;
import com.hotel.backend.dto.FinancialSummaryDto.ChannelBreakdown;
import com.hotel.backend.dto.FinancialSummaryDto.MonthlyRevenue;
import com.hotel.backend.dto.FinancialSummaryDto.YearlyRevenue;
import com.hotel.backend.dto.PagedResponseDto;
import com.hotel.backend.models.Transaction;
import com.mongodb.client.AggregateIterable;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static com.hotel.backend.services.FinancialAggregationHelper.CHANNEL_CARD;
import static com.hotel.backend.services.FinancialAggregationHelper.CHANNEL_CASH;
import static com.hotel.backend.services.FinancialAggregationHelper.CHANNEL_OTHER;
import static com.hotel.backend.services.FinancialAggregationHelper.CHANNEL_VIETQR;
import static com.hotel.backend.services.FinancialAggregationHelper.SERVICE_PATTERN;
import static com.hotel.backend.services.FinancialAggregationHelper.indexMonthlyDocs;
import static com.hotel.backend.services.FinancialAggregationHelper.newChannelBreakdown;
import static com.hotel.backend.services.FinancialAggregationHelper.toDouble;
import static com.hotel.backend.services.FinancialAggregationHelper.toLong;

@Service
@RequiredArgsConstructor
public class FinancialSummaryService {

    private record ChannelSummaryStats(
            double totalCollected,
            double totalGrossCollected,
            double totalRefunded,
            double totalRoomRevenue,
            double totalServiceRevenue,
            double totalDepositCollected,
            long totalTransactionCount,
            long approvedTransactionCount,
            long pendingTransactionCount,
            long cancelledTransactionCount,
            long pendingVietQrCount,
            double vietQrTotal,
            double cashTotal,
            double cardTotal,
            double otherChannelTotal,
            Map<String, ChannelBreakdown> channels
    ) {
    }

    private record BookingFacetStats(
            Map<String, Document> monthlyBookingMap,
            Map<String, Document> monthlyNightsMap,
            double totalDepositHolding,
            double totalPenaltyRevenue,
            long pendingDepositConfirmationCount
    ) {
    }

    private record PendingRefundStats(long count, double totalAmount) {
    }

    private record TimeSeriesSummary(
            List<YearlyRevenue> yearly,
            List<MonthlyRevenue> monthly
    ) {
    }

    public static boolean isServiceTransaction(Transaction tx) {
        if (tx == null) {
            return false;
        }
        if (tx.getCategory() != null && !tx.getCategory().isBlank()) {
            String normalized = tx.getCategory().trim().toUpperCase();
            if ("SERVICE".equals(normalized)) {
                return true;
            }
            if ("ROOM".equals(normalized)) {
                return false;
            }
        }
        String type = tx.getType();
        return type != null && SERVICE_PATTERN.matcher(type).find();
    }

    private final MongoTemplate mongoTemplate;

    public FinancialSummaryDto getFinancialSummary() {
        ChannelSummaryStats channelStats = aggregateChannelSummary();
        TreeSet<Integer> years = initYearRange();
        Map<String, Document> monthlyTxMap = aggregateMonthlyTransactions(years);
        BookingFacetStats bookingStats = aggregateBookingFacet(years);
        PendingRefundStats pendingRefundStats = aggregatePendingRefunds();
        long pendingDepositTxCount = countActivePendingTransactions();
        TimeSeriesSummary series = buildTimeSeries(years, monthlyTxMap, bookingStats);

        return FinancialSummaryDto.builder()
                .totalCollected(channelStats.totalCollected())
                .totalGrossCollected(channelStats.totalGrossCollected())
                .totalRefunded(channelStats.totalRefunded())
                .pendingRefundAmount(pendingRefundStats.totalAmount())
                .pendingRefundCount(pendingRefundStats.count())
                .totalPenaltyRevenue(bookingStats.totalPenaltyRevenue())
                .totalRoomRevenue(channelStats.totalRoomRevenue())
                .totalServiceRevenue(channelStats.totalServiceRevenue())
                .totalDepositCollected(channelStats.totalDepositCollected())
                .totalDepositHolding(bookingStats.totalDepositHolding())
                .totalTransactionCount(channelStats.totalTransactionCount())
                .approvedTransactionCount(channelStats.approvedTransactionCount())
                .pendingTransactionCount(channelStats.pendingTransactionCount())
                .cancelledTransactionCount(channelStats.cancelledTransactionCount())
                .pendingDepositConfirmationCount(bookingStats.pendingDepositConfirmationCount())
                .pendingDepositTransactionCount(pendingDepositTxCount)
                .pendingVietQrCount(channelStats.pendingVietQrCount())
                .vietQrTotal(channelStats.vietQrTotal())
                .cashTotal(channelStats.cashTotal())
                .cardTotal(channelStats.cardTotal())
                .otherChannelTotal(channelStats.otherChannelTotal())
                .channels(channelStats.channels())
                .yearly(series.yearly())
                .monthly(series.monthly())
                .build();
    }

    public PagedResponseDto<Transaction> getPagedTransactions(
            int page,
            int size,
            String method,
            String status,
            Integer year,
            Integer month,
            String search) {
        if (year != null && (year < 1900 || year > 2200)) {
            throw new IllegalArgumentException("Năm lọc giao dịch không hợp lệ (1900–2200).");
        }
        if (month != null && (month < 1 || month > 12)) {
            throw new IllegalArgumentException("Tháng lọc giao dịch phải từ 1 đến 12.");
        }
        if (search != null && search.length() > 150) {
            throw new IllegalArgumentException("Từ khóa tìm kiếm không được vượt quá 150 ký tự.");
        }
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 200);
        List<Criteria> criteriaList = FinancialAggregationHelper.buildTransactionFilterCriteria(
                method, status, year, month, search);

        Query query = new Query();
        if (!criteriaList.isEmpty()) {
            query.addCriteria(new Criteria().andOperator(criteriaList.toArray(new Criteria[0])));
        }

        long totalElements = mongoTemplate.count(query, Transaction.class);
        query.with(Sort.by(Sort.Direction.DESC, "createdAtInstant")
                        .and(Sort.by(Sort.Direction.DESC, "_id")))
                .with(PageRequest.of(safePage, safeSize));

        List<Transaction> items = mongoTemplate.find(query, Transaction.class);
        int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / safeSize);

        return PagedResponseDto.<Transaction>builder()
                .items(items)
                .totalElements(totalElements)
                .totalPages(totalPages)
                .page(safePage)
                .size(safeSize)
                .hasNext(safePage + 1 < totalPages)
                .hasPrevious(safePage > 0)
                .build();
    }

    private ChannelSummaryStats aggregateChannelSummary() {
        double totalCollected = 0.0;
        double totalGrossCollected = 0.0;
        double totalRefunded = 0.0;
        double totalRoomRevenue = 0.0;
        double totalServiceRevenue = 0.0;
        double totalDepositCollected = 0.0;
        long totalTxCount = 0L;
        long approvedTxCount = 0L;
        long pendingTxCount = 0L;
        long cancelledTxCount = 0L;
        long pendingVietQrCount = 0L;

        Map<String, ChannelBreakdown> channels = new LinkedHashMap<>();
        channels.put(CHANNEL_VIETQR, newChannelBreakdown(CHANNEL_VIETQR));
        channels.put(CHANNEL_CASH, newChannelBreakdown(CHANNEL_CASH));
        channels.put(CHANNEL_CARD, newChannelBreakdown(CHANNEL_CARD));

        AggregateIterable<Document> results = mongoTemplate.getCollection("transactions")
                .aggregate(FinancialAggregationHelper.buildChannelSummaryPipeline());
        for (Document doc : results) {
            Document id = doc.get("_id", Document.class);
            if (id == null) {
                continue;
            }
            String statusCat = id.getString("status");
            String methodCat = id.getString("method");
            long count = toLong(doc.get("count"));
            double totalAmt = toDouble(doc.get("totalAmount"));
            totalTxCount += count;

            if ("APPROVED".equals(statusCat)) {
                approvedTxCount += count;
                totalCollected += totalAmt;
                totalGrossCollected += toDouble(doc.get("grossAmount"));
                totalRefunded += toDouble(doc.get("refundedAmount"));
                totalRoomRevenue += toDouble(doc.get("roomAmount"));
                totalServiceRevenue += toDouble(doc.get("serviceAmount"));
                totalDepositCollected += toDouble(doc.get("depositAmount"));
                ChannelBreakdown cb = channels.computeIfAbsent(methodCat, FinancialAggregationHelper::newChannelBreakdown);
                cb.setTotalAmount(cb.getTotalAmount() + totalAmt);
                cb.setApprovedCount(cb.getApprovedCount() + count);
            } else if ("PENDING".equals(statusCat)) {
                pendingTxCount += count;
                if (CHANNEL_VIETQR.equals(methodCat)) {
                    pendingVietQrCount += count;
                }
                ChannelBreakdown cb = channels.computeIfAbsent(methodCat, FinancialAggregationHelper::newChannelBreakdown);
                cb.setPendingCount(cb.getPendingCount() + count);
                cb.setPendingAmount(cb.getPendingAmount() + totalAmt);
            } else if ("CANCELLED".equals(statusCat)) {
                cancelledTxCount += count;
            }
        }

        ChannelBreakdown otherCb = channels.get(CHANNEL_OTHER);
        if (otherCb != null && otherCb.getTotalAmount() == 0.0
                && otherCb.getApprovedCount() == 0L
                && otherCb.getPendingCount() == 0L
                && otherCb.getPendingAmount() == 0.0) {
            channels.remove(CHANNEL_OTHER);
        }

        double otherTotal = channels.containsKey(CHANNEL_OTHER)
                ? channels.get(CHANNEL_OTHER).getTotalAmount()
                : 0.0;

        return new ChannelSummaryStats(
                totalCollected, totalGrossCollected, totalRefunded,
                totalRoomRevenue, totalServiceRevenue, totalDepositCollected,
                totalTxCount, approvedTxCount, pendingTxCount, cancelledTxCount, pendingVietQrCount,
                channels.get(CHANNEL_VIETQR).getTotalAmount(),
                channels.get(CHANNEL_CASH).getTotalAmount(),
                channels.get(CHANNEL_CARD).getTotalAmount(),
                otherTotal,
                channels
        );
    }

    private TreeSet<Integer> initYearRange() {
        int currentYear = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).getYear();
        int startYear = Math.min(2024, currentYear - 2);
        int endYear = currentYear + 1;
        TreeSet<Integer> years = new TreeSet<>();
        for (int y = startYear; y <= endYear; y++) {
            years.add(y);
        }
        return years;
    }

    private Map<String, Document> aggregateMonthlyTransactions(TreeSet<Integer> years) {
        Map<String, Document> monthlyTxMap = new HashMap<>();
        AggregateIterable<Document> results = mongoTemplate.getCollection("transactions")
                .aggregate(FinancialAggregationHelper.buildMonthlyRevenuePipeline());
        indexMonthlyDocs(results, years, monthlyTxMap);
        return monthlyTxMap;
    }

    private BookingFacetStats aggregateBookingFacet(TreeSet<Integer> years) {
        Map<String, Document> monthlyBookingMap = new HashMap<>();
        Map<String, Document> monthlyNightsMap = new HashMap<>();
        double totalDepositHolding = 0.0;
        double totalPenaltyRevenue = 0.0;
        long pendingDepositConfirmationCount = 0L;

        Document facetResult = mongoTemplate.getCollection("bookings")
                .aggregate(FinancialAggregationHelper.buildBookingFacetPipeline())
                .first();
        if (facetResult != null) {
            indexMonthlyDocs(facetResult.getList("monthlyBookings", Document.class), years, monthlyBookingMap);
            indexMonthlyDocs(facetResult.getList("monthlyNights", Document.class), years, monthlyNightsMap);

            List<Document> depositHoldingDocs = facetResult.getList("depositHolding", Document.class);
            if (depositHoldingDocs != null && !depositHoldingDocs.isEmpty()) {
                totalDepositHolding = toDouble(depositHoldingDocs.get(0).get("total"));
            }

            List<Document> penaltyDocs = facetResult.getList("penaltyRevenue", Document.class);
            if (penaltyDocs != null && !penaltyDocs.isEmpty()) {
                totalPenaltyRevenue = toDouble(penaltyDocs.get(0).get("total"));
            }

            List<Document> pendingBookingDocs = facetResult.getList("pendingDepositBookings", Document.class);
            if (pendingBookingDocs != null && !pendingBookingDocs.isEmpty()) {
                pendingDepositConfirmationCount = toLong(pendingBookingDocs.get(0).get("count"));
            }
        }
        return new BookingFacetStats(
                monthlyBookingMap, monthlyNightsMap, totalDepositHolding, totalPenaltyRevenue, pendingDepositConfirmationCount);
    }

    private PendingRefundStats aggregatePendingRefunds() {
        Document doc = mongoTemplate.getCollection("refund_requests")
                .aggregate(FinancialAggregationHelper.buildPendingRefundsPipeline())
                .first();
        if (doc == null) {
            return new PendingRefundStats(0L, 0.0);
        }
        return new PendingRefundStats(toLong(doc.get("count")), toDouble(doc.get("totalAmount")));
    }

    private long countActivePendingTransactions() {
        Document doc = mongoTemplate.getCollection("transactions")
                .aggregate(FinancialAggregationHelper.buildActivePendingTxCountPipeline())
                .first();
        return doc != null ? toLong(doc.get("count")) : 0L;
    }

    private TimeSeriesSummary buildTimeSeries(
            TreeSet<Integer> years,
            Map<String, Document> monthlyTxMap,
            BookingFacetStats bookingStats) {
        long roomCount = mongoTemplate.getCollection("rooms").countDocuments();
        List<YearlyRevenue> yearlyList = new ArrayList<>();
        List<MonthlyRevenue> monthlyList = new ArrayList<>();

        for (int year : years) {
            double yRoom = 0.0;
            double yService = 0.0;
            double yDeposit = 0.0;
            double yTotal = 0.0;
            long yTxCount = 0L;
            long yBookings = 0L;
            long yNights = 0L;

            for (int month = 1; month <= 12; month++) {
                String key = year + "-" + month;
                Document txDoc = monthlyTxMap.get(key);
                Document bkDoc = bookingStats.monthlyBookingMap().get(key);
                Document nightsDoc = bookingStats.monthlyNightsMap().get(key);

                double roomRev = txDoc != null ? toDouble(txDoc.get("roomRevenue")) : 0.0;
                double serviceRev = txDoc != null ? toDouble(txDoc.get("serviceRevenue")) : 0.0;
                double depositCol = txDoc != null ? toDouble(txDoc.get("depositCollected")) : 0.0;
                double total = txDoc != null ? toDouble(txDoc.get("total")) : 0.0;
                long txCount = txDoc != null ? toLong(txDoc.get("txCount")) : 0L;
                long bookings = bkDoc != null ? toLong(bkDoc.get("bookings")) : 0L;
                long nights = nightsDoc != null ? toLong(nightsDoc.get("nights")) : 0L;

                int daysInMonth = YearMonth.of(year, month).lengthOfMonth();
                int occ = roomCount > 0
                        ? (int) Math.min(100L, Math.round((nights / (roomCount * (double) daysInMonth)) * 100.0))
                        : 0;
                long adr = nights > 0 ? Math.round(roomRev / nights) : 0L;

                monthlyList.add(MonthlyRevenue.builder()
                        .year(year).month(month)
                        .roomRevenue(roomRev).serviceRevenue(serviceRev).depositCollected(depositCol)
                        .total(total).txCount(txCount)
                        .bookings(bookings).nights(nights).occ(occ).adr(adr)
                        .build());

                yRoom += roomRev;
                yService += serviceRev;
                yDeposit += depositCol;
                yTotal += total;
                yTxCount += txCount;
                yBookings += bookings;
                yNights += nights;
            }

            yearlyList.add(YearlyRevenue.builder()
                    .year(year)
                    .roomRevenue(yRoom).serviceRevenue(yService).depositCollected(yDeposit)
                    .total(yTotal).txCount(yTxCount)
                    .bookings(yBookings).nights(yNights)
                    .build());
        }
        return new TimeSeriesSummary(yearlyList, monthlyList);
    }
}
