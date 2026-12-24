import { useMutation } from "@tanstack/react-query";

import { api, newIdempotencyKey } from "../../api/client";
import { problemDetail } from "../../api/errors";
import type { components } from "../../api/schema";
import { Dialog } from "../../components/Dialog";
import { SecretRevealDialog } from "../../components/SecretRevealDialog";
import { Timestamp } from "../../components/Timestamp";

type WebhookEndpoint = components["schemas"]["WebhookEndpoint"];

const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";

/**
 * Asks for confirmation, replaces the endpoint's signing secret and shows the new one once. Render
 * it only while an endpoint is being rotated: the secret lives in this component and goes with it.
 */
export function RotateSecretDialog({
  endpoint,
  onRotated,
  onClose,
}: {
  endpoint: WebhookEndpoint;
  onRotated: () => void;
  onClose: () => void;
}) {
  const rotate = useMutation({
    // The answer holds the secret, so it must not stay in the mutation cache after closing.
    gcTime: 0,
    mutationFn: async () => {
      const { data, error, response } = await api.POST("/v1/webhook_endpoints/{id}/rotate_secret", {
        params: { path: { id: endpoint.id }, header: { "Idempotency-Key": newIdempotencyKey() } },
      });
      if (data === undefined) {
        throw new Error(
          problemDetail(error, `POST /v1/webhook_endpoints/${endpoint.id}/rotate_secret failed with ${response.status}`),
        );
      }
      return data;
    },
    onSuccess: onRotated,
  });
  const secret = rotate.data?.secret ?? null;
  const previousExpiry = rotate.data?.previous_secret_expires_at;

  function closeConfirmation(): void {
    // Closing now would rotate the secret without anyone ever seeing the new one.
    if (!rotate.isPending) {
      onClose();
    }
  }

  return (
    <>
      <Dialog open={!rotate.isSuccess} title="Rotate signing secret" onClose={closeConfirmation}>
        <p className="break-all text-sm text-slate-600 dark:text-slate-400">{endpoint.url}</p>
        <p className="mt-3 text-sm">
          This creates a new signing secret and shows it once. The current secret keeps working for
          24 hours, and until then every delivery is signed with both, so you can switch without
          missing one.
        </p>
        {rotate.isError && (
          <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {rotate.error instanceof Error ? rotate.error.message : "The secret could not be rotated."}
          </p>
        )}
        <div className="mt-5 flex justify-end gap-2">
          <button type="button" className={BUTTON} disabled={rotate.isPending} onClick={closeConfirmation}>
            Cancel
          </button>
          <button type="button" className={PRIMARY_BUTTON} disabled={rotate.isPending} onClick={() => rotate.mutate()}>
            {rotate.isPending ? "Rotating…" : "Rotate secret"}
          </button>
        </div>
      </Dialog>

      <SecretRevealDialog open={rotate.isSuccess} title="New signing secret" secret={secret} onClose={onClose}>
        {previousExpiry !== undefined && (
          <p className="mt-3 text-sm">
            The previous secret works until <Timestamp value={previousExpiry} />. Until then every
            delivery is signed with both.
          </p>
        )}
      </SecretRevealDialog>
    </>
  );
}
