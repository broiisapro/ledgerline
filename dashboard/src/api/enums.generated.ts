/*
 * Produced by dashboard/scripts/generate-mocks.mjs from openapi/ledgerline.yaml.
 * Regenerate with: pnpm -C dashboard mocks:generate
 * Do not edit by hand.
 */
/**
 * The contract's string enum values, for selects and filters. The corresponding TypeScript types
 * live in schema.d.ts, which is produced by `pnpm openapi:types`.
 */
export const CurrencyCodeValues = [
  "CAD",
  "USD",
  "EUR",
  "JPY",
] as const;

export const AccountTypeValues = [
  "ASSET",
  "LIABILITY",
  "EQUITY",
  "REVENUE",
  "EXPENSE",
] as const;

export const NormalSideValues = [
  "debit",
  "credit",
] as const;

export const LayerValues = [
  "POSTED",
  "PENDING",
  "ENCUMBERED",
] as const;

export const EntryTypeValues = [
  "TRANSFER",
  "PAYMENT_CAPTURE",
  "SETTLEMENT",
  "REFUND",
  "DISPUTE_DEBIT",
  "DISPUTE_REVERSAL",
  "PAYOUT",
  "HOLD",
  "HOLD_RELEASE",
  "FX_CONVERSION",
  "REVERSAL",
  "PROCESSOR_ADJUSTMENT",
  "OPENING",
] as const;

export const ProblemCodeValues = [
  "invalid_request",
  "idempotency_key_required",
  "unknown_api_version",
  "test_mode_only",
  "unauthenticated",
  "invalid_credentials",
  "csrf_token_invalid",
  "not_found",
  "method_not_allowed",
  "not_implemented",
  "invalid_state_transition",
  "already_reversed",
  "quote_used",
  "idempotency_request_in_progress",
  "unbalanced_entry",
  "currency_mismatch",
  "zero_amount",
  "unknown_account",
  "insufficient_funds",
  "refund_exceeds_captured",
  "quote_expired",
  "idempotency_key_reused",
  "concurrency_conflict",
  "rail_unavailable",
  "rate_limited",
] as const;

export const HoldStateValues = [
  "active",
  "released",
  "captured",
  "expired",
] as const;

export const PaymentIntentStateValues = [
  "requires_payment_method",
  "processing",
  "succeeded",
  "failed",
  "canceled",
  "partially_refunded",
  "refunded",
  "disputed",
  "dispute_lost",
] as const;

export const ReviewStatusValues = [
  "pending",
  "approved",
  "rejected",
] as const;

export const RiskActionValues = [
  "ALLOW",
  "REVIEW",
  "BLOCK",
] as const;

export const RefundStatusValues = [
  "pending",
  "succeeded",
  "failed",
] as const;

export const PayoutStatusValues = [
  "pending",
  "in_transit",
  "paid",
  "failed",
] as const;

export const MoneyRequestStatusValues = [
  "requested",
  "accepted",
  "declined",
  "expired",
  "cancelled",
] as const;

export const MoneyRequestCurrencyValues = [
  "CAD",
] as const;

export const PayoutScheduleModeValues = [
  "daily",
  "manual",
] as const;

export const EventTypeValues = [
  "payment_intent.succeeded",
  "payment_intent.failed",
  "payment_intent.canceled",
  "refund.created",
  "refund.succeeded",
  "dispute.opened",
  "dispute.won",
  "dispute.lost",
  "payout.paid",
  "payout.failed",
  "money_request.created",
  "money_request.accepted",
  "money_request.declined",
  "money_request.expired",
  "endpoint.disabled",
  "reconciliation.completed",
] as const;

export const WebhookEndpointStatusValues = [
  "enabled",
  "disabled",
] as const;

export const WebhookDeliveryStatusValues = [
  "pending",
  "succeeded",
  "failed",
] as const;

export const ReconciliationBreakTypeValues = [
  "MISSING_IN_LEDGER",
  "MISSING_IN_SETTLEMENT",
  "DUPLICATE",
  "AMOUNT_MISMATCH",
] as const;

export const ReconciliationRecordTypeValues = [
  "CHARGE",
  "REFUND",
  "DISPUTE",
  "DISPUTE_REVERSAL",
  "PAYOUT",
  "MONEY_REQUEST",
] as const;

export const ReconciliationRunStatusValues = [
  "running",
  "completed",
  "failed",
] as const;

export const ReconciliationRunTypeValues = [
  "card",
  "rail",
] as const;

export const ApiKeyStatusValues = [
  "active",
  "revoked",
] as const;
