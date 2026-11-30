package com.gonerp.taskmanager.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * Result of importing an Etsy Orders + Order Items export straight into a
 * POD_ORDER board (one card per order, created in the Draft column).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EtsyBoardImportResult {

    private int totalOrders;
    private int createdCount;
    private int skippedCount;
    private int errorCount;
    private String columnTitle;

    @Builder.Default
    private List<CreatedRow> created = new ArrayList<>();
    @Builder.Default
    private List<SkippedRow> skipped = new ArrayList<>();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CreatedRow {
        private String orderId;
        private Long cardId;
        private String customerName;
        private String saleDate;
        private String sku;
        private int itemCount;
    }

    /**
     * An order that was not imported. {@code reasonCode} is one of
     * ALREADY_EXISTS, MISSING_IN_ORDERS_FILE, MISSING_IN_ITEMS_FILE, ERROR.
     * The existing* fields are filled only for ALREADY_EXISTS.
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SkippedRow {
        private String orderId;
        private String saleDate;
        private String customerName;
        private String sku;
        private String reasonCode;
        private String reason;
        private Long existingCardId;
        private String existingCardName;
        private Long existingBoardId;
        private String existingBoardName;
        private String existingColumn;
        private Boolean existingArchived;
    }
}
