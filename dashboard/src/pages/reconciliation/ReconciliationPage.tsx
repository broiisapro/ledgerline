import { PlaceholderPage } from "../../components/PlaceholderPage";

export function ReconciliationPage() {
  return (
    <PlaceholderPage
      title="Reconciliation"
      description="Runs, break counts by type, break detail with both sides, and the CSV download (FR-1.24)."
      endpoints={[
        "GET /v1/reconciliation/runs",
        "GET /v1/reconciliation/runs/{id}/breaks",
        "GET /v1/reconciliation/runs/{id}/breaks.csv",
      ]}
    />
  );
}
