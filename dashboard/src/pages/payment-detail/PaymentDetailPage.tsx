import { PlaceholderPage } from "../../components/PlaceholderPage";

export function PaymentDetailPage() {
  return (
    <PlaceholderPage
      title="Payment detail"
      description="Timeline for a payment intent: state transitions, processor attempts with latency and outcome, ledger entries with postings, webhook deliveries, refunds and disputes (FR-1.10, FR-1.29)."
      endpoints={[
        "GET /v1/payment_intents/{id}/timeline",
      ]}
    />
  );
}
