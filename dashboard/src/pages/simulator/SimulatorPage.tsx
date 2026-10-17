import { PlaceholderPage } from "../../components/PlaceholderPage";

export function SimulatorPage() {
  return (
    <PlaceholderPage
      title="Simulator console"
      description="Demo mode only: create a test payment with any test token, advance the simulated clock, run settlement and reconciliation, and toggle failure injection (FR-1.29)."
      endpoints={[
        "POST /sim-control/clock/advance",
        "POST /sim-control/settlement/run",
        "PUT /sim-control/faults",
      ]}
    />
  );
}
