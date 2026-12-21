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
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class FinancialSummaryService {

    private static final String CHANNEL_VIETQR = "VietQR";
    private static final String CHANNEL_CASH = "Tiền mặt";
    private static final String CHANNEL_CARD = "Thẻ tín dụng";
    private static final String CHANNEL_OTHER = "Khác";

    private static final List<String> UNCONFIRMED_TX_STATUSES =
            List.of("Chờ xác nhận", "Chờ thanh toán", "Đã hủy");
    private static final List<String> INACTIVE_BOOKING_STATUSES =
            List.of("Đã hủy", "Hết hạn giữ chỗ");
    private static final List<String> NON_STAY_BOOKING_STATUSES =
            List.of("Đã hủy", "Hết hạn giữ chỗ", "Đang giữ chỗ");
    private static final List<String> DEPOSIT_HOLDING_STATUSES =
            List.of("Chờ check-in", "Chờ xác nhận thanh toán", "Đã check-in");
    private static final List<String> TERMINAL_OR_INACTIVE_BOOKING_STATUSES =
            List.of("Đã hủy", "Hết hạn giữ chỗ", "Đã hoàn thành");
    private static final List<String> CARD_METHOD_ALIASES =
            List.of("Thẻ tín dụng", "Thẻ POS", "POS");

    private static final String SERVICE_REGEX = "dịch vụ|minibar|mini-bar|ẩm thực|spa|buffet|giặt ủi|đưa đón";
    private static final Pattern SERVICE_PATTERN =
            Pattern.compile(SERVICE_REGEX, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final String DEPOSIT_REGEX = "cọc|50%";
    private static final String HOTEL_TIMEZONE = "Asia/Ho_Chi_Minh";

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
        double totalCollected = 0.0;
        double totalRoomRevenue = 0.0;
        double totalServiceRevenue = 0.0;
        double totalDepositCollected = 0.0;
        long totalTransactionCount = 0L;
        long approvedTransactionCount = 0L;
        long pendingTransactionCount = 0L;
        long cancelledTransactionCount = 0L;
        long pendingVietQrCount = 0L;

        Map<String, ChannelBreakdown> channels = new LinkedHashMap<>();
        channels.put(CHANNEL_VIETQR, newChannelBreakdown(CHANNEL_VIETQR));
        channels.put(CHANNEL_CASH, newChannelBreakdown(CHANNEL_CASH));
        channels.put(CHANNEL_CARD, newChannelBreakdown(CHANNEL_CARD));

        // Aggregate overall transaction totals by status and payment channel
        List<Document> channelPipeline = Arrays.asList(
                new Document("$project", new Document()
                        .append("amount", new Document("$ifNull", Arrays.asList("$amount", 0.0)))
                        .append("statusCategory", new Document("$switch", new Document()
                                .append("branches", Arrays.asList(
                                        new Document("case", new Document("$eq", Arrays.asList("$status", "Chờ xác nhận")))
                                                .append("then", "PENDING"),
                                        new Document("case", new Document("$eq", Arrays.asList("$status", "Đã hủy")))
                                                .append("then", "CANCELLED"),
                                        new Document("case", new Document("$eq", Arrays.asList("$status", "Chờ thanh toán")))
                                                .append("then", "UNPAID")
                                ))
                                .append("default", "APPROVED")))
                        .append("methodCategory", new Document("$switch", new Document()
                                .append("branches", Arrays.asList(
                                        new Document("case", new Document("$eq", Arrays.asList("$method", CHANNEL_VIETQR)))
                                                .append("then", CHANNEL_VIETQR),
                                        new Document("case", new Document("$eq", Arrays.asList("$method", CHANNEL_CASH)))
                                                .append("then", CHANNEL_CASH),
                                        new Document("case", new Document("$in", Arrays.asList(
                                                new Document("$ifNull", Arrays.asList("$method", "")),
                                                CARD_METHOD_ALIASES)))
                                                .append("then", CHANNEL_CARD)
                                ))
                                .append("default", CHANNEL_OTHER)))
                        .append("isService", buildIsServiceExpression())
                        .append("isDeposit", buildRegexMatch("$type", DEPOSIT_REGEX))
                ),
                new Document("$group", new Document()
                        .append("_id", new Document()
                                .append("status", "$statusCategory")
                                .append("method", "$methodCategory"))
                        .append("count", new Document("$sum", 1L))
                        .append("totalAmount", new Document("$sum", "$amount"))
                        .append("roomAmount", new Document("$sum",
                                new Document("$cond", Arrays.asList("$isService", 0.0, "$amount"))))
                        .append("serviceAmount", new Document("$sum",
                                new Document("$cond", Arrays.asList("$isService", "$amount", 0.0))))
                        .append("depositAmount", new Document("$sum",
                                new Document("$cond", Arrays.asList("$isDeposit", "$amount", 0.0))))
                )
        );

        AggregateIterable<Document> channelResults =
                mongoTemplate.getCollection("transactions").aggregate(channelPipeline);
        for (Document doc : channelResults) {
            Document id = doc.get("_id", Document.class);
            if (id == null) continue;
            String statusCat = id.getString("status");
            String methodCat = id.getString("method");
            long count = toLong(doc.get("count"));
            double totalAmt = toDouble(doc.get("totalAmount"));
            double roomAmt = toDouble(doc.get("roomAmount"));
            double serviceAmt = toDouble(doc.get("serviceAmount"));
            double depositAmt = toDouble(doc.get("depositAmount"));

            totalTransactionCount += count;

            if ("APPROVED".equals(statusCat)) {
                approvedTransactionCount += count;
                totalCollected += totalAmt;
                totalRoomRevenue += roomAmt;
                totalServiceRevenue += serviceAmt;
                totalDepositCollected += depositAmt;

                ChannelBreakdown cb = channels.computeIfAbsent(methodCat, FinancialSummaryService::newChannelBreakdown);
                cb.setTotalAmount(cb.getTotalAmount() + totalAmt);
                cb.setApprovedCount(cb.getApprovedCount() + count);
            } else if ("PENDING".equals(statusCat)) {
                pendingTransactionCount += count;
                if (CHANNEL_VIETQR.equals(methodCat)) {
                    pendingVietQrCount += count;
                }
                ChannelBreakdown cb = channels.computeIfAbsent(methodCat, FinancialSummaryService::newChannelBreakdown);
                cb.setPendingCount(cb.getPendingCount() + count);
                cb.setPendingAmount(cb.getPendingAmount() + totalAmt);
            } else if ("CANCELLED".equals(statusCat)) {
                cancelledTransactionCount += count;
            }
        }

        ChannelBreakdown otherCb = channels.get(CHANNEL_OTHER);
        if (otherCb != null && otherCb.getTotalAmount() == 0.0
                && otherCb.getApprovedCount() == 0L
                && otherCb.getPendingCount() == 0L
                && otherCb.getPendingAmount() == 0.0) {
            channels.remove(CHANNEL_OTHER);
        }

        double vietQrTotal = channels.get(CHANNEL_VIETQR).getTotalAmount();
        double cashTotal = channels.get(CHANNEL_CASH).getTotalAmount();
        double cardTotal = channels.get(CHANNEL_CARD).getTotalAmount();
        double otherChannelTotal = channels.containsKey(CHANNEL_OTHER)
                ? channels.get(CHANNEL_OTHER).getTotalAmount()
                : 0.0;

        // Aggregate monthly room and service revenue from confirmed transactions
        Document firstDateToken = new Document("$arrayElemAt", Arrays.asList(
                new Document("$split", Arrays.asList(
                        new Document("$ifNull", Arrays.asList("$date", "")),
                        " "
                )),
                0
        ));

        List<Document> monthlyTxPipeline = Arrays.asList(
                new Document("$match", new Document("status", new Document("$nin", UNCONFIRMED_TX_STATUSES))),
                new Document("$addFields", new Document()
                        .append("parsedDate", new Document("$dateFromString", new Document()
                                .append("dateString", firstDateToken)
                                .append("format", "%d/%m/%Y")
                                .append("onError", null)
                                .append("onNull", null)))
                        .append("createdAtDate", new Document("$cond", Arrays.asList(
                                new Document("$eq", Arrays.asList(
                                        new Document("$type", "$createdAtInstant"),
                                        "date")),
                                "$createdAtInstant",
                                null
                        )))
                ),
                new Document("$addFields", new Document()
                        .append("amount", new Document("$ifNull", Arrays.asList("$amount", 0.0)))
                        .append("resolvedYear", new Document("$ifNull", Arrays.asList(
                                "$year",
                                new Document("$ifNull", Arrays.asList(
                                        new Document("$year", new Document()
                                                .append("date", "$createdAtDate")
                                                .append("timezone", HOTEL_TIMEZONE)),
                                        new Document("$year", "$parsedDate")
                                ))
                        )))
                        .append("resolvedMonth", new Document("$ifNull", Arrays.asList(
                                "$month",
                                new Document("$ifNull", Arrays.asList(
                                        new Document("$month", new Document()
                                                .append("date", "$createdAtDate")
                                                .append("timezone", HOTEL_TIMEZONE)),
                                        new Document("$month", "$parsedDate")
                                ))
                        )))
                        .append("isService", buildIsServiceExpression())
                        .append("isDeposit", buildRegexMatch("$type", DEPOSIT_REGEX))
                ),
                new Document("$match", new Document()
                        .append("resolvedYear", new Document("$ne", null))
                        .append("resolvedMonth", new Document("$gte", 1).append("$lte", 12))),
                new Document("$group", new Document()
                        .append("_id", new Document()
                                .append("year", "$resolvedYear")
                                .append("month", "$resolvedMonth"))
                        .append("total", new Document("$sum", "$amount"))
                        .append("roomRevenue", new Document("$sum",
                                new Document("$cond", Arrays.asList("$isService", 0.0, "$amount"))))
                        .append("serviceRevenue", new Document("$sum",
                                new Document("$cond", Arrays.asList("$isService", "$amount", 0.0))))
                        .append("depositCollected", new Document("$sum",
                                new Document("$cond", Arrays.asList("$isDeposit", "$amount", 0.0))))
                        .append("txCount", new Document("$sum", 1L))
                ),
                new Document("$sort", new Document("_id.year", 1).append("_id.month", 1))
        );

        Map<String, Document> monthlyTxMap = new HashMap<>();
        int currentYear = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).getYear();
        int startYear = Math.min(2024, currentYear - 2);
        int endYear = currentYear + 1;
        TreeSet<Integer> years = new TreeSet<>();
        for (int y = startYear; y <= endYear; y++) {
            years.add(y);
        }

        AggregateIterable<Document> monthlyTxResults =
                mongoTemplate.getCollection("transactions").aggregate(monthlyTxPipeline);
        for (Document doc : monthlyTxResults) {
            Document id = doc.get("_id", Document.class);
            if (id == null) continue;
            int y = (int) toLong(id.get("year"));
            int m = (int) toLong(id.get("month"));
            if (y < 1900 || y > 2200 || m < 1 || m > 12) continue;
            years.add(y);
            monthlyTxMap.put(y + "-" + m, doc);
        }

        // Compute monthly bookings, stayed nights, held deposits, and pending payment verifications
        Document parsedCheckIn = new Document("$ifNull", Arrays.asList(
                new Document("$dateFromString", new Document()
                        .append("dateString", "$checkIn")
                        .append("format", "%Y-%m-%d")
                        .append("onError", null)
                        .append("onNull", null)),
                new Document("$dateFromString", new Document()
                        .append("dateString", "$checkIn")
                        .append("format", "%d/%m/%Y")
                        .append("onError", null)
                        .append("onNull", null))
        ));
        Document parsedCheckOut = new Document("$ifNull", Arrays.asList(
                new Document("$dateFromString", new Document()
                        .append("dateString", "$checkOut")
                        .append("format", "%Y-%m-%d")
                        .append("onError", null)
                        .append("onNull", null)),
                new Document("$dateFromString", new Document()
                        .append("dateString", "$checkOut")
                        .append("format", "%d/%m/%Y")
                        .append("onError", null)
                        .append("onNull", null))
        ));
        Document diffDaysExpr = new Document("$cond", Arrays.asList(
                new Document("$and", Arrays.asList(
                        new Document("$ne", Arrays.asList("$parsedCheckIn", null)),
                        new Document("$ne", Arrays.asList("$parsedCheckOut", null))
                )),
                new Document("$dateDiff", new Document()
                        .append("startDate", "$parsedCheckIn")
                        .append("endDate", "$parsedCheckOut")
                        .append("unit", "day")),
                1
        ));
        Document rawEffectiveNightsExpr = new Document("$cond", Arrays.asList(
                new Document("$gt", Arrays.asList(new Document("$ifNull", Arrays.asList("$nights", 0)), 0)),
                "$nights",
                new Document("$cond", Arrays.asList(
                        new Document("$gt", Arrays.asList(diffDaysExpr, 0)),
                        diffDaysExpr,
                        1
                ))
        ));
        Document clampedEffectiveNightsExpr = new Document("$min", Arrays.asList(
                90,
                new Document("$max", Arrays.asList(1, new Document("$toInt", rawEffectiveNightsExpr)))
        ));

        Document facetStage = new Document("$facet", new Document()
                .append("monthlyBookings", Arrays.asList(
                        new Document("$match", new Document("status", new Document("$nin", NON_STAY_BOOKING_STATUSES))),
                        new Document("$addFields", new Document("parsedCheckIn", parsedCheckIn)),
                        new Document("$match", new Document("parsedCheckIn", new Document("$ne", null))),
                        new Document("$group", new Document()
                                .append("_id", new Document()
                                        .append("year", new Document("$year", "$parsedCheckIn"))
                                        .append("month", new Document("$month", "$parsedCheckIn")))
                                .append("bookings", new Document("$sum", 1L))
                        )
                ))
                .append("monthlyNights", Arrays.asList(
                        new Document("$match", new Document("status", new Document("$nin", NON_STAY_BOOKING_STATUSES))),
                        new Document("$addFields", new Document()
                                .append("parsedCheckIn", parsedCheckIn)
                                .append("parsedCheckOut", parsedCheckOut)),
                        new Document("$match", new Document("parsedCheckIn", new Document("$ne", null))),
                        new Document("$addFields", new Document("effectiveNights", clampedEffectiveNightsExpr)),
                        new Document("$addFields", new Document("nightOffsets",
                                new Document("$range", Arrays.asList(0, "$effectiveNights")))),
                        new Document("$unwind", "$nightOffsets"),
                        new Document("$addFields", new Document("stayDate", new Document("$dateAdd", new Document()
                                .append("startDate", "$parsedCheckIn")
                                .append("unit", "day")
                                .append("amount", "$nightOffsets")))),
                        new Document("$group", new Document()
                                .append("_id", new Document()
                                        .append("year", new Document("$year", "$stayDate"))
                                        .append("month", new Document("$month", "$stayDate")))
                                .append("nights", new Document("$sum", 1L))
                        )
                ))
                .append("depositHolding", Arrays.asList(
                        new Document("$match", new Document("status", new Document("$in", DEPOSIT_HOLDING_STATUSES))),
                        new Document("$group", new Document()
                                .append("_id", null)
                                .append("total", new Document("$sum", new Document("$ifNull", Arrays.asList("$paidAmount", 0.0)))))
                ))
                .append("pendingDepositBookings", Arrays.asList(
                        new Document("$match", new Document("status", "Chờ xác nhận thanh toán")),
                        new Document("$count", "count")
                ))
        );

        Map<String, Document> monthlyBookingMap = new HashMap<>();
        Map<String, Document> monthlyNightsMap = new HashMap<>();
        double totalDepositHolding = 0.0;
        long pendingDepositConfirmationCount = 0L;

        Document facetResult = mongoTemplate.getCollection("bookings")
                .aggregate(List.of(facetStage))
                .first();
        if (facetResult != null) {
            List<Document> monthlyBookings = facetResult.getList("monthlyBookings", Document.class);
            if (monthlyBookings != null) {
                for (Document doc : monthlyBookings) {
                    Document id = doc.get("_id", Document.class);
                    if (id == null) continue;
                    int y = (int) toLong(id.get("year"));
                    int m = (int) toLong(id.get("month"));
                    if (y < 1900 || y > 2200 || m < 1 || m > 12) continue;
                    years.add(y);
                    monthlyBookingMap.put(y + "-" + m, doc);
                }
            }

            List<Document> monthlyNights = facetResult.getList("monthlyNights", Document.class);
            if (monthlyNights != null) {
                for (Document doc : monthlyNights) {
                    Document id = doc.get("_id", Document.class);
                    if (id == null) continue;
                    int y = (int) toLong(id.get("year"));
                    int m = (int) toLong(id.get("month"));
                    if (y < 1900 || y > 2200 || m < 1 || m > 12) continue;
                    years.add(y);
                    monthlyNightsMap.put(y + "-" + m, doc);
                }
            }

            List<Document> depositHoldingDocs = facetResult.getList("depositHolding", Document.class);
            if (depositHoldingDocs != null && !depositHoldingDocs.isEmpty()) {
                totalDepositHolding = toDouble(depositHoldingDocs.get(0).get("total"));
            }

            List<Document> pendingBookingDocs = facetResult.getList("pendingDepositBookings", Document.class);
            if (pendingBookingDocs != null && !pendingBookingDocs.isEmpty()) {
                pendingDepositConfirmationCount = toLong(pendingBookingDocs.get(0).get("count"));
            }
        }

        // Count pending deposit transactions linked to active bookings or standalone records
        List<Document> activePendingTxPipeline = Arrays.asList(
                new Document("$match", new Document("status", "Chờ xác nhận")),
                new Document("$lookup", new Document()
                        .append("from", "bookings")
                        .append("localField", "bookingId")
                        .append("foreignField", "_id")
                        .append("as", "linkedBooking")),
                new Document("$match", new Document("$or", Arrays.asList(
                        new Document("linkedBooking", new Document("$size", 0)),
                        new Document("linkedBooking.0.status", new Document("$nin", TERMINAL_OR_INACTIVE_BOOKING_STATUSES))
                ))),
                new Document("$count", "count")
        );

        long pendingDepositTransactionCount = 0L;
        Document pendingTxCountDoc = mongoTemplate.getCollection("transactions")
                .aggregate(activePendingTxPipeline)
                .first();
        if (pendingTxCountDoc != null) {
            pendingDepositTransactionCount = toLong(pendingTxCountDoc.get("count"));
        }

        // Build continuous yearly and monthly summary series with occupancy and ADR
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
                Document bkDoc = monthlyBookingMap.get(key);
                Document nightsDoc = monthlyNightsMap.get(key);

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
                        .year(year)
                        .month(month)
                        .roomRevenue(roomRev)
                        .serviceRevenue(serviceRev)
                        .depositCollected(depositCol)
                        .total(total)
                        .txCount(txCount)
                        .bookings(bookings)
                        .nights(nights)
                        .occ(occ)
                        .adr(adr)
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
                    .roomRevenue(yRoom)
                    .serviceRevenue(yService)
                    .depositCollected(yDeposit)
                    .total(yTotal)
                    .txCount(yTxCount)
                    .bookings(yBookings)
                    .nights(yNights)
                    .build());
        }

        return FinancialSummaryDto.builder()
                .totalCollected(totalCollected)
                .totalRoomRevenue(totalRoomRevenue)
                .totalServiceRevenue(totalServiceRevenue)
                .totalDepositCollected(totalDepositCollected)
                .totalDepositHolding(totalDepositHolding)
                .totalTransactionCount(totalTransactionCount)
                .approvedTransactionCount(approvedTransactionCount)
                .pendingTransactionCount(pendingTransactionCount)
                .cancelledTransactionCount(cancelledTransactionCount)
                .pendingDepositConfirmationCount(pendingDepositConfirmationCount)
                .pendingDepositTransactionCount(pendingDepositTransactionCount)
                .pendingVietQrCount(pendingVietQrCount)
                .vietQrTotal(vietQrTotal)
                .cashTotal(cashTotal)
                .cardTotal(cardTotal)
                .otherChannelTotal(otherChannelTotal)
                .channels(channels)
                .yearly(yearlyList)
                .monthly(monthlyList)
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
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 200);

        List<Criteria> criteriaList = new ArrayList<>();

        if (method != null && !method.isBlank() && !"ALL".equalsIgnoreCase(method.trim())) {
            String m = method.trim();
            if ("Thẻ tín dụng".equalsIgnoreCase(m)
                    || "Thẻ POS".equalsIgnoreCase(m)
                    || "POS".equalsIgnoreCase(m)) {
                criteriaList.add(Criteria.where("method").in(CARD_METHOD_ALIASES));
            } else {
                criteriaList.add(Criteria.where("method").is(m));
            }
        }

        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status.trim())) {
            String s = status.trim();
            if ("Đã hoàn tất".equalsIgnoreCase(s)) {
                criteriaList.add(Criteria.where("status").nin(UNCONFIRMED_TX_STATUSES));
            } else {
                criteriaList.add(Criteria.where("status").is(s));
            }
        }

        if (year != null) {
            criteriaList.add(Criteria.where("year").is(year));
        }

        if (month != null && month >= 1 && month <= 12) {
            criteriaList.add(Criteria.where("month").is(month));
        }

        if (search != null && !search.isBlank()) {
            String quoted = Pattern.quote(search.trim());
            criteriaList.add(new Criteria().orOperator(
                    Criteria.where("_id").regex(quoted, "i"),
                    Criteria.where("bookingId").regex(quoted, "i"),
                    Criteria.where("customerName").regex(quoted, "i"),
                    Criteria.where("type").regex(quoted, "i")
            ));
        }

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

    private static ChannelBreakdown newChannelBreakdown(String method) {
        return ChannelBreakdown.builder()
                .method(method)
                .totalAmount(0.0)
                .approvedCount(0L)
                .pendingCount(0L)
                .pendingAmount(0.0)
                .build();
    }

    private static Document buildIsServiceExpression() {
        Document normalizedCategory = new Document("$toUpper",
                new Document("$trim", new Document("input",
                        new Document("$ifNull", Arrays.asList("$category", "")))));
        return new Document("$switch", new Document()
                .append("branches", Arrays.asList(
                        new Document("case", new Document("$eq", Arrays.asList(normalizedCategory, "SERVICE")))
                                .append("then", true),
                        new Document("case", new Document("$eq", Arrays.asList(normalizedCategory, "ROOM")))
                                .append("then", false)
                ))
                .append("default", buildRegexMatch("$type", SERVICE_REGEX)));
    }

    private static Document buildRegexMatch(String fieldPath, String regex) {
        return new Document("$regexMatch", new Document()
                .append("input", new Document("$ifNull", Arrays.asList(fieldPath, "")))
                .append("regex", regex)
                .append("options", "i"));
    }

    private static double toDouble(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        return 0.0;
    }

    private static long toLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        return 0L;
    }
}
