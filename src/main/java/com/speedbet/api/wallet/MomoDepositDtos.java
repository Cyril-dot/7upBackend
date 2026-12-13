package com.speedbet.api.wallet;

import jakarta.validation.constraints.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public class MomoDepositDtos {

    // ── User submits a deposit ────────────────────────────────────────────────
    @Getter @Setter
    public static class SubmitRequest {

        // v258: the Transaction ID is OPTIONAL — Chuks's spec lists only
        // screenshot + amount sent + sender name. The SA verifies from the
        // screenshot; a TxID is only a bonus when the user has one.
        @Size(max = 32)
        private String transactionId;

        @NotNull(message = "Amount sent is required")
        @DecimalMin(value = "1.00", message = "Amount sent must be positive")
        private BigDecimal ghsAmountSent;

        // v258: optional — the server defaults it to ghsAmountSent when
        // absent. Kept (not dropped) because the SA queue's approve
        // prefill reads it.
        @DecimalMin(value = "1.00", message = "Expected credit must be positive")
        private BigDecimal expectedGhsCredit;

        // v258: REQUIRED — the SA matches the payment by the sender's name.
        @NotBlank(message = "Your name is required")
        @Size(max = 256)
        private String senderName;

        // v258: REQUIRED — the receipt screenshot is the proof the SA
        // verifies against (hosted URL, uploaded by the browser first).
        @NotBlank(message = "Payment receipt is required")
        @Size(max = 2000000, message = "Screenshot is too large")
        private String screenshotUrl;

        @Size(max = 1000)
        private String userNote;            // optional

        // v262: which independent manual receiving option the user paid:
        // NUMBER (default for older clients) or MERCHANT_CODE. The server
        // gates the submit against that option's own details + switch.
        @Size(max = 20)
        private String manualOption;
    }

    // ── Admin approves ────────────────────────────────────────────────────────
    @Getter @Setter
    public static class ApproveRequest {

        @NotNull(message = "Credited GH₵ amount is required")
        @DecimalMin(value = "1.00", message = "Credited amount must be positive")
        private BigDecimal creditedGhsAmount;

        @Size(max = 1000)
        private String adminNote;           // optional
    }

    // ── Admin rejects ─────────────────────────────────────────────────────────
    @Getter @Setter
    public static class RejectRequest {

        @NotBlank(message = "A rejection reason is required")
        @Size(max = 1000)
        private String adminNote;
    }

    // ── Response (user + admin) ───────────────────────────────────────────────
    @Getter @Builder
    public static class DepositResponse {
        private UUID          id;
        private UUID          userId;
        private String        userEmail;
        private String        transactionId;
        private BigDecimal    ghsAmountSent;
        private BigDecimal    expectedGhsCredit;
        private BigDecimal    creditedGhsAmount;
        private String        senderName;
        private String        screenshotUrl;
        private boolean       hasScreenshot;
        private String        userNote;
        private String        manualOption;
        private MomoDepositStatus status;
        private UUID          reviewedBy;
        private Instant       reviewedAt;
        private String        adminNote;
        private UUID          walletTransactionId;
        private Instant       createdAt;
        private Instant       updatedAt;

        public static DepositResponse from(MomoDeposit d) {
            return from(d, null);
        }
        public static DepositResponse from(MomoDeposit d, String userEmail) {
            return from(d, userEmail, true);
        }

        /**
         * @param includeScreenshot false for LIST responses — a page of full
         *        receipt URLs is cheap, but the list must stay light and the
         *        single-deposit GET is where the SA opens the proof. Kept in
         *        parity with BankDepositDtos so the SA queue behaves the same.
         */
        public static DepositResponse from(MomoDeposit d, String userEmail, boolean includeScreenshot) {
            return DepositResponse.builder()
                    .id(d.getId())
                    .userId(d.getUserId())
                    .userEmail(userEmail)
                    .transactionId(d.getTransactionId())
                    .ghsAmountSent(d.getGhsAmountSent())
                    .expectedGhsCredit(d.getExpectedGhsCredit())
                    .creditedGhsAmount(d.getCreditedGhsAmount())
                    .senderName(d.getSenderName())
                    .screenshotUrl(includeScreenshot ? d.getScreenshotUrl() : null)
                    .hasScreenshot(d.getScreenshotUrl() != null && !d.getScreenshotUrl().isBlank())
                    .userNote(d.getUserNote())
                    .manualOption(d.getManualOption())
                    .status(d.getStatus())
                    .reviewedBy(d.getReviewedBy())
                    .reviewedAt(d.getReviewedAt())
                    .adminNote(d.getAdminNote())
                    .walletTransactionId(d.getWalletTransactionId())
                    .createdAt(d.getCreatedAt())
                    .updatedAt(d.getUpdatedAt())
                    .build();
        }
    }
}
