import { PlaceholderPage } from "../../components/PlaceholderPage";

export function BalancesPage() {
  return (
    <PlaceholderPage
      title="Balances"
      description="Pending, posted and available balances per currency, with an as-of picker that calls the point-in-time balance endpoint (FR-1.4, FR-1.7)."
      endpoints={[
        "GET /v1/balances",
        "GET /v1/ledger/accounts/{id}/balances",
      ]}
    />
  );
}
