package com.hotel.backend.services;

import com.hotel.backend.dto.FinancialSummaryDto.ChannelBreakdown;
import org.bson.Document;
import org.springframework.data.mongodb.core.query.Criteria;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

final class FinancialAggregationHelper {

    static final String CHANNEL_VIETQR = "VietQR";
    static final String CHANNEL_CASH = "Tiền mặt";
    static final String CHANNEL_CARD = "Thẻ tín dụng";
    static final String CHANNEL_OTHER = "Khác";

    static final List<String> UNCONFIRMED_TX_STATUSES =
            List.of("Chờ xác nhận", "Chờ thanh toán", "Đã hủy");
    static final List<String> NON_STAY_BOOKING_STATUSES =
            List.of("Đã hủy", "Hết hạn giữ chỗ", "Đang giữ chỗ", "Không đến");
    static final List<String> DEPOSIT_HOLDING_STATUSES =
            List.of("Chờ check-in", "Chờ xác nhận thanh toán", "Đã check-in");
    static final List<String> TERMINAL_OR_INACTIVE_BOOKING_STATUSES =
            List.of("Đã hủy", "Hết hạn giữ chỗ", "Đã hoàn thành", "Không đến");
    static final List<String> PENALTY_BOOKING_STATUSES =
            List.of("Đã hủy", "Không đến");
    static final List<String> OPEN_REFUND_STATUSES =
            List.of("PENDING_APPROVAL", "APPROVED");
    static final List<String> CARD_METHOD_ALIASES =
            List.of("Thẻ tín dụng", "Thẻ POS", "POS");

    static final String SERVICE_REGEX = "dịch vụ|minibar|mini-bar|ẩm thực|spa|buffet|giặt ủi|đưa đón";
    static final Pattern SERVICE_PATTERN =
            Pattern.compile(SERVICE_REGEX, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    static final String DEPOSIT_REGEX = "cọc|50%";
    static final String HOTEL_TIMEZONE = "Asia/Ho_Chi_Minh";

    private FinancialAggregationHelper() {
    }

    static List<Document> buildChannelSummaryPipeline() {
        Document statusCategory = new Document("$switch", new Document()
                .append("branches", Arrays.asList(
                        new Document("case", new Document("$eq", Arrays.asList("$status", "Chờ xác nhận")))
                                .append("then", "PENDING"),
                        new Document("case", new Document("$eq", Arrays.asList("$status", "Đã hủy")))
                                .append("then", "CANCELLED"),
                        new Document("case", new Document("$eq", Arrays.asList("$status", "Chờ thanh toán")))
                                .append("then", "UNPAID")
                ))
                .append("default", "APPROVED"));

        Document methodCategory = new Document("$switch", new Document()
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
                .append("default", CHANNEL_OTHER));

        Document isOutflowExpr = buildIsOutflowExpression();
        Document signedAmountExpr = new Document("$cond", Arrays.asList(
                "$isOutflow",
                new Document("$multiply", Arrays.asList("$rawAmount", -1.0)),
                "$rawAmount"));

        return Arrays.asList(
                new Document("$project", new Document()
                        .append("rawAmount", new Document("$ifNull", Arrays.asList("$amount", 0.0)))
                        .append("isOutflow", isOutflowExpr)
                        .append("statusCategory", statusCategory)
                        .append("methodCategory", methodCategory)
                        .append("isService", buildIsServiceExpression())
                        .append("isDeposit", buildRegexMatch("$type", DEPOSIT_REGEX))),
                new Document("$project", new Document()
                        .append("rawAmount", "$rawAmount")
                        .append("signedAmount", signedAmountExpr)
                        .append("isOutflow", "$isOutflow")
                        .append("statusCategory", "$statusCategory")
                        .append("methodCategory", "$methodCategory")
                        .append("isService", "$isService")
                        .append("isDeposit", "$isDeposit")),
                new Document("$group", new Document()
                        .append("_id", new Document()
                                .append("status", "$statusCategory")
                                .append("method", "$methodCategory"))
                        .append("count", new Document("$sum", 1L))
                        .append("totalAmount", new Document("$sum", "$signedAmount"))
                        .append("grossAmount", new Document("$sum",
                                new Document("$cond", Arrays.asList("$isOutflow", 0.0, "$rawAmount"))))
                        .append("refundedAmount", new Document("$sum",
                                new Document("$cond", Arrays.asList("$isOutflow", "$rawAmount", 0.0))))
                        .append("roomAmount", new Document("$sum",
                                new Document("$cond", Arrays.asList(
                                        new Document("$or", Arrays.asList("$isService", "$isOutflow")),
                                        0.0, "$rawAmount"))))
                        .append("serviceAmount", new Document("$sum",
                                new Document("$cond", Arrays.asList(
                                        new Document("$and", Arrays.asList("$isService", new Document("$not", "$isOutflow"))),
                                        "$rawAmount", 0.0))))
                        .append("depositAmount", new Document("$sum",
                                new Document("$cond", Arrays.asList(
                                        new Document("$and", Arrays.asList("$isDeposit", new Document("$not", "$isOutflow"))),
                                        "$rawAmount", 0.0)))))
        );
    }

    static List<Document> buildMonthlyRevenuePipeline() {
        Document firstDateToken = new Document("$arrayElemAt", Arrays.asList(
                new Document("$split", Arrays.asList(
                        new Document("$ifNull", Arrays.asList("$date", "")), " ")),
                0
        ));
        Document resolvedYear = buildDatePartFallback("$year", "date", "$createdAtDate", "$parsedDate");
        Document resolvedMonth = buildDatePartFallback("$month", "date", "$createdAtDate", "$parsedDate");

        return Arrays.asList(
                new Document("$match", new Document("status", new Document("$nin", UNCONFIRMED_TX_STATUSES))),
                new Document("$addFields", new Document()
                        .append("parsedDate", new Document("$dateFromString", new Document()
                                .append("dateString", firstDateToken)
                                .append("format", "%d/%m/%Y")
                                .append("onError", null)
                                .append("onNull", null)))
                        .append("createdAtDate", new Document("$cond", Arrays.asList(
                                new Document("$eq", Arrays.asList(
                                        new Document("$type", "$createdAtInstant"), "date")),
                                "$createdAtInstant",
                                null)))),
                new Document("$addFields", new Document()
                        .append("rawAmount", new Document("$ifNull", Arrays.asList("$amount", 0.0)))
                        .append("isOutflow", buildIsOutflowExpression())
                        .append("resolvedYear", resolvedYear)
                        .append("resolvedMonth", resolvedMonth)
                        .append("isService", buildIsServiceExpression())
                        .append("isDeposit", buildRegexMatch("$type", DEPOSIT_REGEX))),
                new Document("$addFields", new Document("signedAmount",
                        new Document("$cond", Arrays.asList(
                                "$isOutflow",
                                new Document("$multiply", Arrays.asList("$rawAmount", -1.0)),
                                "$rawAmount")))),
                new Document("$match", new Document()
                        .append("resolvedYear", new Document("$ne", null))
                        .append("resolvedMonth", new Document("$gte", 1).append("$lte", 12))),
                new Document("$group", new Document()
                        .append("_id", new Document()
                                .append("year", "$resolvedYear")
                                .append("month", "$resolvedMonth"))
                        .append("total", new Document("$sum", "$signedAmount"))
                        .append("roomRevenue", new Document("$sum",
                                new Document("$cond", Arrays.asList(
                                        "$isOutflow",
                                        new Document("$multiply", Arrays.asList("$rawAmount", -1.0)),
                                        new Document("$cond", Arrays.asList("$isService", 0.0, "$rawAmount"))))))
                        .append("serviceRevenue", new Document("$sum",
                                new Document("$cond", Arrays.asList(
                                        new Document("$and", Arrays.asList("$isService", new Document("$not", "$isOutflow"))),
                                        "$rawAmount", 0.0))))
                        .append("depositCollected", new Document("$sum",
                                new Document("$cond", Arrays.asList(
                                        new Document("$and", Arrays.asList("$isDeposit", new Document("$not", "$isOutflow"))),
                                        "$rawAmount", 0.0))))
                        .append("txCount", new Document("$sum", 1L))),
                new Document("$sort", new Document("_id.year", 1).append("_id.month", 1))
        );
    }

    static List<Document> buildBookingFacetPipeline() {
        Document parsedCheckIn = buildDateParserExpr("$checkIn");
        Document parsedCheckOut = buildDateParserExpr("$checkOut");
        Document clampedNights = buildClampedEffectiveNightsExpr();

        Document facet = new Document("$facet", new Document()
                .append("monthlyBookings", Arrays.asList(
                        new Document("$match", new Document("status", new Document("$nin", NON_STAY_BOOKING_STATUSES))),
                        new Document("$addFields", new Document("parsedCheckIn", parsedCheckIn)),
                        new Document("$match", new Document("parsedCheckIn", new Document("$ne", null))),
                        new Document("$group", new Document()
                                .append("_id", new Document()
                                        .append("year", new Document("$year", "$parsedCheckIn"))
                                        .append("month", new Document("$month", "$parsedCheckIn")))
                                .append("bookings", new Document("$sum", 1L)))))
                .append("monthlyNights", Arrays.asList(
                        new Document("$match", new Document("status", new Document("$nin", NON_STAY_BOOKING_STATUSES))),
                        new Document("$addFields", new Document()
                                .append("parsedCheckIn", parsedCheckIn)
                                .append("parsedCheckOut", parsedCheckOut)),
                        new Document("$match", new Document("parsedCheckIn", new Document("$ne", null))),
                        new Document("$addFields", new Document("effectiveNights", clampedNights)),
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
                                .append("nights", new Document("$sum", 1L)))))
                .append("depositHolding", Arrays.asList(
                        new Document("$match", new Document("status", new Document("$in", DEPOSIT_HOLDING_STATUSES))),
                        new Document("$group", new Document()
                                .append("_id", null)
                                .append("total", new Document("$sum", new Document("$ifNull", Arrays.asList("$paidAmount", 0.0)))))))
                .append("pendingDepositBookings", Arrays.asList(
                        new Document("$match", new Document("status", "Chờ xác nhận thanh toán")),
                        new Document("$count", "count")))
                .append("penaltyRevenue", Arrays.asList(
                        new Document("$match", new Document("status", new Document("$in", PENALTY_BOOKING_STATUSES))),
                        new Document("$group", new Document()
                                .append("_id", null)
                                .append("total", new Document("$sum", new Document("$ifNull", Arrays.asList("$cancellationFee", 0.0)))))))
        );
        return List.of(facet);
    }

    static List<Document> buildActivePendingTxCountPipeline() {
        return Arrays.asList(
                new Document("$match", new Document("status", "Chờ xác nhận")),
                new Document("$lookup", new Document()
                        .append("from", "bookings")
                        .append("localField", "bookingId")
                        .append("foreignField", "_id")
                        .append("as", "linkedBooking")),
                new Document("$match", new Document("$or", Arrays.asList(
                        new Document("linkedBooking", new Document("$size", 0)),
                        new Document("linkedBooking.0.status", new Document("$nin", TERMINAL_OR_INACTIVE_BOOKING_STATUSES))))),
                new Document("$count", "count")
        );
    }

    static List<Document> buildPendingRefundsPipeline() {
        return Arrays.asList(
                new Document("$match", new Document("status", new Document("$in", OPEN_REFUND_STATUSES))),
                new Document("$group", new Document()
                        .append("_id", null)
                        .append("count", new Document("$sum", 1L))
                        .append("totalAmount", new Document("$sum", new Document("$ifNull", Arrays.asList("$refundableAmount", 0.0)))))
        );
    }

    static Document buildIsOutflowExpression() {
        Document normalizedDirection = new Document("$toUpper",
                new Document("$trim", new Document("input",
                        new Document("$ifNull", Arrays.asList("$direction", "")))));
        Document normalizedCategory = new Document("$toUpper",
                new Document("$trim", new Document("input",
                        new Document("$ifNull", Arrays.asList("$category", "")))));
        return new Document("$or", Arrays.asList(
                new Document("$eq", Arrays.asList(normalizedDirection, "OUT")),
                new Document("$eq", Arrays.asList(normalizedCategory, "REFUND"))
        ));
    }

    static Document buildIsServiceExpression() {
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

    static Document buildRegexMatch(String fieldPath, String regex) {
        return new Document("$regexMatch", new Document()
                .append("input", new Document("$ifNull", Arrays.asList(fieldPath, "")))
                .append("regex", regex)
                .append("options", "i"));
    }

    static ChannelBreakdown newChannelBreakdown(String method) {
        return ChannelBreakdown.builder()
                .method(method)
                .totalAmount(0.0)
                .approvedCount(0L)
                .pendingCount(0L)
                .pendingAmount(0.0)
                .build();
    }

    static double toDouble(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0.0;
    }

    static long toLong(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    static void indexMonthlyDocs(Iterable<Document> docs, TreeSet<Integer> years, Map<String, Document> target) {
        if (docs == null) {
            return;
        }
        for (Document doc : docs) {
            Document id = doc.get("_id", Document.class);
            if (id == null) {
                continue;
            }
            int y = (int) toLong(id.get("year"));
            int m = (int) toLong(id.get("month"));
            if (y < 1900 || y > 2200 || m < 1 || m > 12) {
                continue;
            }
            years.add(y);
            target.put(y + "-" + m, doc);
        }
    }

    static List<Criteria> buildTransactionFilterCriteria(
            String method, String status, Integer year, Integer month, String search) {
        List<Criteria> criteriaList = new ArrayList<>();
        if (method != null && !method.isBlank() && !"ALL".equalsIgnoreCase(method.trim())) {
            String m = method.trim();
            if ("Thẻ tín dụng".equalsIgnoreCase(m) || "Thẻ POS".equalsIgnoreCase(m) || "POS".equalsIgnoreCase(m)) {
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
        return criteriaList;
    }

    private static Document buildDatePartFallback(
            String op, String dateParam, String instantFieldRef, String parsedDateRef) {
        String storedField = "$year".equals(op) ? "$year" : "$month";
        return new Document("$ifNull", Arrays.asList(
                storedField,
                new Document("$ifNull", Arrays.asList(
                        new Document(op, new Document()
                                .append(dateParam, instantFieldRef)
                                .append("timezone", HOTEL_TIMEZONE)),
                        new Document(op, parsedDateRef)
                ))
        ));
    }

    private static Document buildDateParserExpr(String fieldRef) {
        return new Document("$ifNull", Arrays.asList(
                new Document("$dateFromString", new Document()
                        .append("dateString", fieldRef)
                        .append("format", "%Y-%m-%d")
                        .append("onError", null)
                        .append("onNull", null)),
                new Document("$dateFromString", new Document()
                        .append("dateString", fieldRef)
                        .append("format", "%d/%m/%Y")
                        .append("onError", null)
                        .append("onNull", null))
        ));
    }

    private static Document buildClampedEffectiveNightsExpr() {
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
        Document rawNightsExpr = new Document("$cond", Arrays.asList(
                new Document("$gt", Arrays.asList(new Document("$ifNull", Arrays.asList("$nights", 0)), 0)),
                "$nights",
                new Document("$cond", Arrays.asList(
                        new Document("$gt", Arrays.asList(diffDaysExpr, 0)),
                        diffDaysExpr,
                        1
                ))
        ));
        return new Document("$min", Arrays.asList(
                90,
                new Document("$max", Arrays.asList(1, new Document("$toInt", rawNightsExpr)))
        ));
    }
}
