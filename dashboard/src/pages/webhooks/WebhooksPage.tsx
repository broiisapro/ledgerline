import { PlaceholderPage } from "../../components/PlaceholderPage";

export function WebhooksPage() {
  return (
    <PlaceholderPage
      title="Webhooks"
      description="Endpoints, the delivery log with per-attempt detail, resend, and the reveal-once signing secret (FR-1.20)."
      endpoints={[
        "GET /v1/webhook_endpoints",
        "GET /v1/webhook_endpoints/{id}/deliveries",
        "POST /v1/webhook_deliveries/{id}/retry",
      ]}
    />
  );
}
