import { PlaceholderPage } from "../../components/PlaceholderPage";

export function LedgerExplorerPage() {
  return (
    <PlaceholderPage
      title="Ledger explorer"
      description="Accounts, journal entries with expandable postings, a trial balance with a visible all-zero indicator, and a reverse-entry action with confirmation (FR-1.3, FR-1.8)."
      endpoints={[
        "GET /v1/ledger/accounts",
        "GET /v1/ledger/entries",
        "POST /v1/ledger/entries/{id}/reverse",
        "GET /v1/ledger/trial_balance",
      ]}
    />
  );
}
