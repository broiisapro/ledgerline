import { PlaceholderPage } from "../../components/PlaceholderPage";

export function ApiKeysPage() {
  return (
    <PlaceholderPage
      title="API keys"
      description="Create a key with the reveal-once modal, roll it, or revoke it (FR-1.22)."
      endpoints={[
        "GET /v1/api_keys",
        "POST /v1/api_keys",
        "POST /v1/api_keys/{id}/roll",
        "POST /v1/api_keys/{id}/revoke",
      ]}
    />
  );
}
