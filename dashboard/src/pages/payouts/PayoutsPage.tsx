import { PlaceholderPage } from "../../components/PlaceholderPage";

export function PayoutsPage() {
  return (
    <PlaceholderPage
      title="Payouts"
      description="Payout history and the daily-or-manual payout schedule, including encumbered funds and failures (FR-1.16)."
      endpoints={[
        "GET /v1/payouts",
        "GET /v1/payout_schedule",
      ]}
    />
  );
}
