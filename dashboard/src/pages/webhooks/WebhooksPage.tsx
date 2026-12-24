import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { problemDetail } from "../../api/errors";
import { EventTypeValues, WebhookDeliveryStatusValues } from "../../api/enums.generated";
import type { components } from "../../api/schema";
import { Dialog } from "../../components/Dialog";
import { SecretRevealDialog } from "../../components/SecretRevealDialog";
import { Timestamp } from "../../components/Timestamp";
import { RotateSecretDialog } from "./RotateSecretDialog";

type EventType = components["schemas"]["EventType"];
type WebhookDelivery = components["schemas"]["WebhookDelivery"];
type WebhookDeliveryStatus = components["schemas"]["WebhookDeliveryStatus"];
type WebhookEndpoint = components["schemas"]["WebhookEndpoint"];

const PAGE_SIZE = 10;
const API_VERSIONS = ["2026-11-01", "2027-02-01"] as const;
const INPUT =
  "mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const SMALL_BUTTON =
  "rounded-md border border-slate-300 px-2 py-1 text-xs font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";

const ENDPOINT_STATUS_STYLES: Record<WebhookEndpoint["status"], string> = {
  enabled: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  disabled: "bg-slate-200 text-slate-700 dark:bg-slate-800 dark:text-slate-300",
};
const DELIVERY_STATUS_STYLES: Record<WebhookDeliveryStatus, string> = {
  pending: "bg-amber-100 text-amber-900 dark:bg-amber-950 dark:text-amber-200",
  succeeded: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  failed: "bg-red-100 text-red-900 dark:bg-red-950 dark:text-red-200",
};

/**
 * FR-1.29's webhooks page: endpoints with create and secret rotation (each secret revealed once)
 * and edit, and a delivery log per endpoint with every attempt's status code, latency, error class
 * and response excerpt, plus a resend action.
 */
export function WebhooksPage() {
  const queryClient = useQueryClient();

  const [endpointCursorStack, setEndpointCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [deliveryCursorStack, setDeliveryCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [selectedEndpointId, setSelectedEndpointId] = useState<string | null>(null);
  const [deliveryStatus, setDeliveryStatus] = useState<WebhookDeliveryStatus | "">("");
  const [status, setStatus] = useState<string | null>(null);

  const [createOpen, setCreateOpen] = useState(false);
  const [createUrl, setCreateUrl] = useState("");
  const [createVersion, setCreateVersion] = useState<string>("2027-02-01");
  const [createEvents, setCreateEvents] = useState<Set<EventType>>(new Set(["payment_intent.succeeded"]));
  const [createdSecret, setCreatedSecret] = useState<string | null>(null);

  const [editing, setEditing] = useState<WebhookEndpoint | null>(null);
  const [editEvents, setEditEvents] = useState<Set<EventType>>(new Set());
  const [editEnabled, setEditEnabled] = useState(true);

  const [rotating, setRotating] = useState<WebhookEndpoint | null>(null);

  const endpointCursor = endpointCursorStack.at(-1);
  const deliveryCursor = deliveryCursorStack.at(-1);

  const endpoints = useQuery({
    queryKey: ["webhook-endpoints", { cursor: endpointCursor }],
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/webhook_endpoints", {
        params: { query: { limit: PAGE_SIZE, cursor: endpointCursor } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/webhook_endpoints failed with ${response.status}`));
      }
      return data;
    },
  });
  const endpointRows = endpoints.data?.data ?? [];
  const selectedEndpoint = endpointRows.find((endpoint) => endpoint.id === selectedEndpointId) ?? null;

  const deliveries = useQuery({
    queryKey: ["webhook-deliveries", selectedEndpointId, deliveryStatus, { cursor: deliveryCursor }],
    enabled: selectedEndpointId !== null,
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const endpointId = selectedEndpointId ?? "";
      const { data, error, response } = await api.GET("/v1/webhook_endpoints/{id}/deliveries", {
        params: {
          path: { id: endpointId },
          query: {
            limit: PAGE_SIZE,
            cursor: deliveryCursor,
            status: deliveryStatus === "" ? undefined : deliveryStatus,
          },
        },
      });
      if (data === undefined) {
        throw new Error(
          problemDetail(error, `GET /v1/webhook_endpoints/${endpointId}/deliveries failed with ${response.status}`),
        );
      }
      return data;
    },
  });

  const createEndpoint = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.POST("/v1/webhook_endpoints", {
        params: { header: { "Idempotency-Key": newIdempotencyKey() } },
        body: { url: createUrl, enabled_events: [...createEvents], api_version: createVersion },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /v1/webhook_endpoints failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (endpoint) => {
      void queryClient.invalidateQueries({ queryKey: ["webhook-endpoints"] });
      setCreateOpen(false);
      setCreateUrl("");
      setCreateEvents(new Set(["payment_intent.succeeded"]));
      setStatus(`Endpoint ${endpoint.id} created.`);
      if (endpoint.secret !== undefined) {
        setCreatedSecret(endpoint.secret);
      }
    },
  });

  const updateEndpoint = useMutation({
    mutationFn: async (endpoint: WebhookEndpoint) => {
      const { data, error, response } = await api.PATCH("/v1/webhook_endpoints/{id}", {
        params: {
          path: { id: endpoint.id },
          header: { "Idempotency-Key": newIdempotencyKey() },
        },
        body: { enabled_events: [...editEvents], enabled: editEnabled },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `PATCH /v1/webhook_endpoints/${endpoint.id} failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (endpoint) => {
      void queryClient.invalidateQueries({ queryKey: ["webhook-endpoints"] });
      setEditing(null);
      setStatus(`Endpoint ${endpoint.id} updated.`);
    },
  });

  const retryDelivery = useMutation({
    mutationFn: async (deliveryId: string) => {
      const { data, error, response } = await api.POST("/v1/webhook_deliveries/{id}/retry", {
        params: { path: { id: deliveryId }, header: { "Idempotency-Key": newIdempotencyKey() } },
      });
      if (data === undefined) {
        throw new Error(
          problemDetail(error, `POST /v1/webhook_deliveries/${deliveryId}/retry failed with ${response.status}`),
        );
      }
      return data;
    },
    onSuccess: (delivery) => {
      void queryClient.invalidateQueries({ queryKey: ["webhook-deliveries"] });
      setStatus(`Delivery ${delivery.id} queued for another attempt.`);
    },
  });

  function openEdit(endpoint: WebhookEndpoint): void {
    setEditing(endpoint);
    setEditEvents(new Set(endpoint.enabled_events));
    setEditEnabled(endpoint.status === "enabled");
    updateEndpoint.reset();
  }

  return (
    <section aria-labelledby="webhooks-title" className="space-y-6">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 id="webhooks-title" className="text-xl font-semibold tracking-tight">
            Webhooks
          </h1>
          <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
            Endpoints receive signed events at the API version they pin. Registering one returns
            its signing secret exactly once.
          </p>
        </div>
        <button type="button" className={PRIMARY_BUTTON} onClick={() => setCreateOpen(true)}>
          Create endpoint
        </button>
      </div>

      {status !== null && (
        <p role="status" className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200">
          {status}
        </p>
      )}

      <section aria-labelledby="endpoints-title" className="space-y-3">
        <h2 id="endpoints-title" className="text-lg font-semibold tracking-tight">
          Endpoints
        </h2>

        {endpoints.isPending ? (
          <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
            Loading endpoints…
          </p>
        ) : endpoints.isError ? (
          <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
            {endpoints.error instanceof Error ? endpoints.error.message : "The endpoints could not be loaded."}
          </p>
        ) : (
          <ul aria-label="Webhook endpoints" className="space-y-3">
            {endpointRows.map((endpoint) => (
              <li key={endpoint.id} className="rounded-lg border border-slate-200 bg-white p-3 dark:border-slate-800 dark:bg-slate-900">
                <div className="flex flex-wrap items-center gap-2">
                  <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${ENDPOINT_STATUS_STYLES[endpoint.status]}`}>
                    {endpoint.status}
                  </span>
                  <span className="break-all font-medium">{endpoint.url}</span>
                  <code className="font-mono text-xs text-slate-500 dark:text-slate-400">{endpoint.id}</code>
                  <Timestamp value={endpoint.created_at} className="ml-auto text-xs text-slate-500 dark:text-slate-400" />
                </div>
                <p className="mt-2 text-xs text-slate-600 dark:text-slate-400">
                  API version {endpoint.api_version} · {endpoint.enabled_events.length} event(s):{" "}
                  {endpoint.enabled_events.join(", ")}
                </p>
                <div className="mt-2 flex flex-wrap gap-2">
                  <button
                    type="button"
                    className={SMALL_BUTTON}
                    aria-pressed={selectedEndpointId === endpoint.id}
                    onClick={() => {
                      setSelectedEndpointId((current) => (current === endpoint.id ? null : endpoint.id));
                      setDeliveryCursorStack([undefined]);
                    }}
                  >
                    {selectedEndpointId === endpoint.id ? "Hide deliveries" : "View deliveries"}
                  </button>
                  <button type="button" className={SMALL_BUTTON} onClick={() => openEdit(endpoint)}>
                    Edit
                  </button>
                  <button type="button" className={SMALL_BUTTON} onClick={() => setRotating(endpoint)}>
                    Rotate secret
                  </button>
                </div>
              </li>
            ))}
            {endpointRows.length === 0 && (
              <li className="rounded-md border border-dashed border-slate-300 px-3 py-6 text-center text-sm text-slate-500 dark:text-slate-400 dark:border-slate-700 ">
                No webhook endpoints yet.
              </li>
            )}
          </ul>
        )}

        <div className="flex flex-wrap items-center justify-between gap-3">
          <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
            {endpoints.isPending ? "Loading…" : `${endpointRows.length} on this page`}
          </p>
          <div className="flex items-center gap-2">
            <button
              type="button"
              className={BUTTON}
              disabled={endpointCursorStack.length === 1 || endpoints.isFetching}
              onClick={() => setEndpointCursorStack((stack) => stack.slice(0, -1))}
            >
              Previous
            </button>
            <span className="text-sm">Page {endpointCursorStack.length}</span>
            <button
              type="button"
              className={BUTTON}
              disabled={(endpoints.data?.next_cursor ?? null) === null || endpoints.isFetching}
              onClick={() => {
                const next = endpoints.data?.next_cursor;
                if (next !== null && next !== undefined) {
                  setEndpointCursorStack((stack) => [...stack, next]);
                }
              }}
            >
              Next
            </button>
          </div>
        </div>
      </section>

      {selectedEndpoint !== null && (
        <section aria-labelledby="deliveries-title" className="space-y-3">
          <div className="flex flex-wrap items-end justify-between gap-3">
            <h2 id="deliveries-title" className="text-lg font-semibold tracking-tight">
              Deliveries · {selectedEndpoint.url}
            </h2>
            <div>
              <label htmlFor="delivery-status-filter" className="text-sm font-medium">
                Status
              </label>
              <select
                id="delivery-status-filter"
                value={deliveryStatus}
                onChange={(event) => {
                  setDeliveryStatus(event.target.value as WebhookDeliveryStatus | "");
                  setDeliveryCursorStack([undefined]);
                }}
                className="ml-2 rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
              >
                <option value="">All</option>
                {WebhookDeliveryStatusValues.map((value) => (
                  <option key={value} value={value}>
                    {value}
                  </option>
                ))}
              </select>
            </div>
          </div>

          {deliveries.isPending ? (
            <p role="status" className="text-sm text-slate-500 dark:text-slate-400">
              Loading deliveries…
            </p>
          ) : deliveries.isError ? (
            <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
              {deliveries.error instanceof Error ? deliveries.error.message : "The deliveries could not be loaded."}
            </p>
          ) : (
            <>
              <ul aria-label="Webhook deliveries" className="space-y-3">
                {(deliveries.data?.data ?? []).map((delivery) => (
                  <DeliveryCard
                    key={delivery.id}
                    delivery={delivery}
                    resending={retryDelivery.isPending && retryDelivery.variables === delivery.id}
                    onResend={() => retryDelivery.mutate(delivery.id)}
                  />
                ))}
                {(deliveries.data?.data ?? []).length === 0 && (
                  <li className="rounded-md border border-dashed border-slate-300 px-3 py-6 text-center text-sm text-slate-500 dark:text-slate-400 dark:border-slate-700 ">
                    No deliveries match this filter.
                  </li>
                )}
              </ul>
              <div className="flex flex-wrap items-center justify-between gap-3">
                <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
                  {deliveries.isPending ? "Loading…" : `${deliveries.data?.data.length ?? 0} on this page`}
                </p>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    className={BUTTON}
                    disabled={deliveryCursorStack.length === 1 || deliveries.isFetching}
                    onClick={() => setDeliveryCursorStack((stack) => stack.slice(0, -1))}
                  >
                    Previous
                  </button>
                  <span className="text-sm">Page {deliveryCursorStack.length}</span>
                  <button
                    type="button"
                    className={BUTTON}
                    disabled={(deliveries.data?.next_cursor ?? null) === null || deliveries.isFetching}
                    onClick={() => {
                      const next = deliveries.data?.next_cursor;
                      if (next !== null && next !== undefined) {
                        setDeliveryCursorStack((stack) => [...stack, next]);
                      }
                    }}
                  >
                    Next
                  </button>
                </div>
              </div>
            </>
          )}
        </section>
      )}

      <Dialog open={createOpen} title="Create webhook endpoint" onClose={() => setCreateOpen(false)}>
        <form
          onSubmit={(event) => {
            event.preventDefault();
            if (createUrl.trim() !== "" && createEvents.size > 0) {
              createEndpoint.mutate();
            }
          }}
        >
          <label htmlFor="endpoint-url" className="block text-sm font-medium">
            Endpoint URL
          </label>
          <input
            id="endpoint-url"
            type="url"
            required
            value={createUrl}
            onChange={(event) => setCreateUrl(event.target.value)}
            placeholder="https://merchant.example.test/hooks/ledgerline"
            className={INPUT}
          />
          <label htmlFor="endpoint-version" className="mt-4 block text-sm font-medium">
            API version
          </label>
          <select
            id="endpoint-version"
            value={createVersion}
            onChange={(event) => setCreateVersion(event.target.value)}
            className={INPUT}
          >
            {API_VERSIONS.map((version) => (
              <option key={version} value={version}>
                {version}
              </option>
            ))}
          </select>
          <div className="mt-4">
            <EventCheckboxes selected={createEvents} onChange={setCreateEvents} />
          </div>
          {createEndpoint.isError && (
            <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
              {createEndpoint.error instanceof Error ? createEndpoint.error.message : "The endpoint could not be created."}
            </p>
          )}
          <div className="mt-5 flex justify-end gap-2">
            <button type="button" className={BUTTON} onClick={() => setCreateOpen(false)}>
              Cancel
            </button>
            <button type="submit" className={PRIMARY_BUTTON} disabled={createUrl.trim() === "" || createEvents.size === 0 || createEndpoint.isPending}>
              {createEndpoint.isPending ? "Creating…" : "Create endpoint"}
            </button>
          </div>
        </form>
      </Dialog>

      <Dialog
        open={editing !== null}
        title="Edit webhook endpoint"
        onClose={() => {
          setEditing(null);
          updateEndpoint.reset();
        }}
      >
        {editing !== null && (
          <form
            onSubmit={(event) => {
              event.preventDefault();
              if (editEvents.size > 0) {
                updateEndpoint.mutate(editing);
              }
            }}
          >
            <p className="break-all text-sm text-slate-600 dark:text-slate-400">{editing.url}</p>
            <div className="mt-4">
              <EventCheckboxes selected={editEvents} onChange={setEditEvents} />
            </div>
            <label className="mt-4 flex items-center gap-2 text-sm">
              <input
                type="checkbox"
                checked={editEnabled}
                onChange={(event) => setEditEnabled(event.target.checked)}
              />
              Deliveries enabled
            </label>
            <p className="mt-2 text-xs text-slate-500 dark:text-slate-400">
              The endpoint renders payloads at {editing.api_version}; the contract has no field to
              change the version after creation.
            </p>
            {updateEndpoint.isError && (
              <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
                {updateEndpoint.error instanceof Error ? updateEndpoint.error.message : "The endpoint could not be updated."}
              </p>
            )}
            <div className="mt-5 flex justify-end gap-2">
              <button
                type="button"
                className={BUTTON}
                onClick={() => {
                  setEditing(null);
                  updateEndpoint.reset();
                }}
              >
                Cancel
              </button>
              <button type="submit" className={PRIMARY_BUTTON} disabled={editEvents.size === 0 || updateEndpoint.isPending}>
                {updateEndpoint.isPending ? "Saving…" : "Save endpoint"}
              </button>
            </div>
          </form>
        )}
      </Dialog>

      <SecretRevealDialog
        open={createdSecret !== null}
        title="Signing secret"
        secret={createdSecret}
        onClose={() => setCreatedSecret(null)}
      />

      {rotating !== null && (
        <RotateSecretDialog
          endpoint={rotating}
          onRotated={() => setStatus(`Signing secret of endpoint ${rotating.id} rotated.`)}
          onClose={() => setRotating(null)}
        />
      )}
    </section>
  );
}

function EventCheckboxes({
  selected,
  onChange,
}: {
  selected: ReadonlySet<EventType>;
  onChange: (next: Set<EventType>) => void;
}) {
  return (
    <fieldset>
      <legend className="text-sm font-medium">Enabled events</legend>
      <div className="mt-1 grid grid-cols-1 gap-1 sm:grid-cols-2">
        {EventTypeValues.map((eventType) => (
          <label key={eventType} className="flex items-center gap-2 text-sm">
            <input
              type="checkbox"
              checked={selected.has(eventType)}
              onChange={(event) => {
                const next = new Set(selected);
                if (event.target.checked) {
                  next.add(eventType);
                } else {
                  next.delete(eventType);
                }
                onChange(next);
              }}
              className="h-4 w-4 rounded border-slate-300 accent-sky-600"
            />
            {eventType}
          </label>
        ))}
      </div>
    </fieldset>
  );
}

function DeliveryCard({
  delivery,
  resending,
  onResend,
}: {
  delivery: WebhookDelivery;
  resending: boolean;
  onResend: () => void;
}) {
  const [open, setOpen] = useState(false);
  const attempts = delivery.attempts ?? [];
  return (
    <li className="rounded-lg border border-slate-200 bg-white p-3 dark:border-slate-800 dark:bg-slate-900">
      <div className="flex flex-wrap items-center gap-2">
        <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${DELIVERY_STATUS_STYLES[delivery.status]}`}>
          {delivery.status}
        </span>
        <span className="text-sm font-medium">{delivery.type}</span>
        <code className="font-mono text-xs text-slate-500 dark:text-slate-400">{delivery.id}</code>
        <span className="text-xs text-slate-500 dark:text-slate-400">
          {delivery.attempt_count} attempt(s)
        </span>
        <Timestamp value={delivery.created_at} className="ml-auto text-xs text-slate-500 dark:text-slate-400" />
      </div>
      {delivery.next_attempt_at !== undefined && (
        <p className="mt-1 text-xs text-amber-700 dark:text-amber-300">
          Next attempt <Timestamp value={delivery.next_attempt_at} />
        </p>
      )}
      <div className="mt-2 flex flex-wrap gap-2">
        <button type="button" className={SMALL_BUTTON} aria-expanded={open} onClick={() => setOpen((current) => !current)}>
          {open ? "Hide" : "Show"} attempts
        </button>
        <button type="button" className={SMALL_BUTTON} onClick={onResend} disabled={resending}>
          {resending ? "Resending…" : "Resend"}
        </button>
      </div>
      {open && (
        <div className="mt-2">
          {attempts.length === 0 ? (
            <p className="text-xs text-slate-500 dark:text-slate-400">No attempts recorded yet.</p>
          ) : (
            <table className="min-w-full text-xs">
              <caption className="sr-only">Attempts of delivery {delivery.id}</caption>
              <thead>
                <tr className="text-left text-slate-500 dark:text-slate-400">
                  <th scope="col" className="py-1 pr-3 font-medium">Attempt</th>
                  <th scope="col" className="py-1 pr-3 font-medium">When</th>
                  <th scope="col" className="py-1 pr-3 font-medium">Result</th>
                  <th scope="col" className="py-1 pr-3 font-medium">Latency</th>
                  <th scope="col" className="py-1 font-medium">Response</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
                {attempts.map((attempt) => (
                  <tr key={attempt.attempt}>
                    <td className="py-1 pr-3">{attempt.attempt}</td>
                    <td className="py-1 pr-3">
                      <Timestamp value={attempt.attempted_at} />
                    </td>
                    <td className="py-1 pr-3">
                      {attempt.status_code !== undefined
                        ? `HTTP ${attempt.status_code}${attempt.error !== undefined ? ` · ${attempt.error}` : ""}`
                        : (attempt.error ?? "unknown")}
                    </td>
                    <td className="py-1 pr-3 tabular-nums">
                      {attempt.latency_ms !== undefined ? `${attempt.latency_ms} ms` : "—"}
                    </td>
                    <td className="py-1">
                      {attempt.response_snippet !== undefined ? (
                        <code className="break-all font-mono">{attempt.response_snippet}</code>
                      ) : (
                        "—"
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      )}
    </li>
  );
}
