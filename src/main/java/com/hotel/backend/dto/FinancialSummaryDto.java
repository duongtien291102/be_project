package com.hotel.backend.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FinancialSummaryDto {
    private double totalCollected; // Net Revenue = Gross Collected - Total Refunded
    private double totalGrossCollected;
    private double totalRefunded;
    private double pendingRefundAmount;
    private long pendingRefundCount;
    private double totalPenaltyRevenue;
    private double totalRoomRevenue;
    private double totalServiceRevenue;
    private double totalDepositCollected;
    private double totalDepositHolding;
    private long totalTransactionCount;
    private long approvedTransactionCount;
    private long pendingTransactionCount;
    private long cancelledTransactionCount;
    private long pendingDepositConfirmationCount;
    private long pendingDepositTransactionCount;
    private long pendingVietQrCount;
    private double vietQrTotal;
    private double cashTotal;
    private double cardTotal;
    private double otherChannelTotal;
    private Map<String, ChannelBreakdown> channels;
    private List<YearlyRevenue> yearly;
    private List<MonthlyRevenue> monthly;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChannelBreakdown {
        private String method;
        private double totalAmount;
        private long approvedCount;
        private long pendingCount;
        private double pendingAmount;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class YearlyRevenue {
        private int year;
        private double roomRevenue;
        private double serviceRevenue;
        private double depositCollected;
        private double total;
        private long txCount;
        private long bookings;
        private long nights;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MonthlyRevenue {
        private int year;
        private int month;
        private double roomRevenue;
        private double serviceRevenue;
        private double depositCollected;
        private double total;
        private long txCount;
        private long bookings;
        private long nights;
        private int occ;
        private long adr;
    }
}
