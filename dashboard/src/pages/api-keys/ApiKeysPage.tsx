import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";

import { api, newIdempotencyKey } from "../../api/client";
import { problemDetail } from "../../api/errors";
import type { components } from "../../api/schema";
import { Dialog } from "../../components/Dialog";
import { SecretRevealDialog } from "../../components/SecretRevealDialog";
import { Timestamp } from "../../components/Timestamp";

type ApiKey = components["schemas"]["ApiKey"];

const PAGE_SIZE = 10;
const CELL = "px-3 py-2 text-sm";
const INPUT =
  "mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900";
const BUTTON =
  "rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const SMALL_BUTTON =
  "rounded-md border border-slate-300 px-2 py-1 text-xs font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800";
const PRIMARY_BUTTON =
  "rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white";

const STATUS_STYLES: Record<ApiKey["status"], string> = {
  active: "bg-emerald-100 text-emerald-900 dark:bg-emerald-950 dark:text-emerald-200",
  revoked: "bg-slate-200 text-slate-700 dark:bg-slate-800 dark:text-slate-300",
};

/**
 * FR-1.29's API keys page: the list shows only the display prefix, create and roll reveal the new
 * secret exactly once, and revoke asks for confirmation first. Every mutation is
 * session-authenticated, so the client attaches the CSRF token from the session (decision K14).
 */
export function ApiKeysPage() {
  const queryClient = useQueryClient();
  const [cursorStack, setCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState("");
  const [revealedSecret, setRevealedSecret] = useState<string | null>(null);
  const [rolling, setRolling] = useState<ApiKey | null>(null);
  const [revoking, setRevoking] = useState<ApiKey | null>(null);
  const [status, setStatus] = useState<string | null>(null);

  const cursor = cursorStack.at(-1);
  const keys = useQuery({
    queryKey: ["api-keys", { cursor }],
    placeholderData: keepPreviousData,
    queryFn: async () => {
      const { data, error, response } = await api.GET("/v1/api_keys", {
        params: { query: { limit: PAGE_SIZE, cursor } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `GET /v1/api_keys failed with ${response.status}`));
      }
      return data;
    },
  });

  const createKey = useMutation({
    mutationFn: async () => {
      const { data, error, response } = await api.POST("/v1/api_keys", {
        params: { header: { "Idempotency-Key": newIdempotencyKey() } },
        body: { name },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /v1/api_keys failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (key) => {
      void queryClient.invalidateQueries({ queryKey: ["api-keys"] });
      setCreateOpen(false);
      setName("");
      setStatus(`API key ${key.display_prefix}… created.`);
      if (key.secret !== undefined) {
        setRevealedSecret(key.secret);
      }
    },
  });

  const rollKey = useMutation({
    mutationFn: async (key: ApiKey) => {
      const { data, error, response } = await api.POST("/v1/api_keys/{id}/roll", {
        params: { path: { id: key.id }, header: { "Idempotency-Key": newIdempotencyKey() } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /v1/api_keys/${key.id}/roll failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (key) => {
      void queryClient.invalidateQueries({ queryKey: ["api-keys"] });
      setRolling(null);
      setStatus(`API key ${key.display_prefix}… rolled; the previous secret no longer works.`);
      if (key.secret !== undefined) {
        setRevealedSecret(key.secret);
      }
    },
  });

  const revokeKey = useMutation({
    mutationFn: async (key: ApiKey) => {
      const { data, error, response } = await api.POST("/v1/api_keys/{id}/revoke", {
        params: { path: { id: key.id }, header: { "Idempotency-Key": newIdempotencyKey() } },
      });
      if (data === undefined) {
        throw new Error(problemDetail(error, `POST /v1/api_keys/${key.id}/revoke failed with ${response.status}`));
      }
      return data;
    },
    onSuccess: (key) => {
      void queryClient.invalidateQueries({ queryKey: ["api-keys"] });
      setRevoking(null);
      setStatus(`API key ${key.display_prefix}… revoked.`);
    },
  });

  return (
    <section aria-labelledby="api-keys-title" className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 id="api-keys-title" className="text-xl font-semibold tracking-tight">
            API keys
          </h1>
          <p className="mt-1 max-w-3xl text-sm text-slate-600 dark:text-slate-400">
            Secret keys authenticate API requests. Only the display prefix is shown after creation;
            roll issues a new secret and invalidates the old one.
          </p>
        </div>
        <button type="button" className={PRIMARY_BUTTON} onClick={() => setCreateOpen(true)}>
          Create key
        </button>
      </div>

      {status !== null && (
        <p role="status" className="rounded-md bg-emerald-50 px-3 py-2 text-sm text-emerald-800 dark:bg-emerald-950 dark:text-emerald-200">
          {status}
        </p>
      )}

      {keys.isError && (
        <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
          {keys.error instanceof Error ? keys.error.message : "The API keys could not be loaded."}
        </p>
      )}

      <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
        <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-800">
          <caption className="sr-only">API keys</caption>
          <thead className="bg-slate-50 dark:bg-slate-800/50">
            <tr>
              {["Name", "Prefix", "Status", "API version", "Last used", "Created", "Actions"].map((heading) => (
                <th key={heading} scope="col" className={`${CELL} text-left font-medium text-slate-600 dark:text-slate-300`}>
                  {heading}
                </th>
              ))}
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
            {(keys.data?.data ?? []).map((key) => (
              <tr key={key.id}>
                <th scope="row" className={`${CELL} text-left font-medium`}>
                  {key.name}
                </th>
                <td className={`${CELL} font-mono text-xs`}>{key.display_prefix}…</td>
                <td className={CELL}>
                  <span className={`inline-flex rounded-full px-2 py-0.5 text-xs font-medium ${STATUS_STYLES[key.status]}`}>
                    {key.status}
                  </span>
                </td>
                <td className={CELL}>{key.default_api_version}</td>
                <td className={CELL}>
                  {key.last_used_at !== undefined ? <Timestamp value={key.last_used_at} /> : <span className="text-slate-500 dark:text-slate-400">—</span>}
                </td>
                <td className={CELL}>
                  <Timestamp value={key.created_at} />
                </td>
                <td className={`${CELL} whitespace-nowrap`}>
                  {key.status === "active" ? (
                    <div className="flex gap-2">
                      <button type="button" className={SMALL_BUTTON} onClick={() => setRolling(key)}>
                        Roll
                      </button>
                      <button type="button" className={SMALL_BUTTON} onClick={() => setRevoking(key)}>
                        Revoke
                      </button>
                    </div>
                  ) : (
                    <span className="text-xs text-slate-500 dark:text-slate-400">
                      {key.revoked_at !== undefined ? <>revoked <Timestamp value={key.revoked_at} /></> : "revoked"}
                    </span>
                  )}
                </td>
              </tr>
            ))}
            {(keys.data?.data ?? []).length === 0 && (
              <tr>
                <td colSpan={7} className={`${CELL} text-center text-slate-500 dark:text-slate-400`}>
                  {keys.isPending ? "Loading API keys…" : "No API keys yet."}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>

      <div className="flex flex-wrap items-center justify-between gap-3">
        <p role="status" className="text-sm text-slate-600 dark:text-slate-400">
          {keys.isPending ? "Loading…" : `${keys.data?.data.length ?? 0} on this page`}
        </p>
        <div className="flex items-center gap-2">
          <button
            type="button"
            className={BUTTON}
            disabled={cursorStack.length === 1 || keys.isFetching}
            onClick={() => setCursorStack((stack) => stack.slice(0, -1))}
          >
            Previous
          </button>
          <span className="text-sm">Page {cursorStack.length}</span>
          <button
            type="button"
            className={BUTTON}
            disabled={(keys.data?.next_cursor ?? null) === null || keys.isFetching}
            onClick={() => {
              const next = keys.data?.next_cursor;
              if (next !== null && next !== undefined) {
                setCursorStack((stack) => [...stack, next]);
              }
            }}
          >
            Next
          </button>
        </div>
      </div>

      <Dialog open={createOpen} title="Create API key" onClose={() => setCreateOpen(false)}>
        <form
          onSubmit={(event) => {
            event.preventDefault();
            if (name.trim() !== "") {
              createKey.mutate();
            }
          }}
        >
          <label htmlFor="api-key-name" className="block text-sm font-medium">
            Name
          </label>
          <input
            id="api-key-name"
            required
            value={name}
            onChange={(event) => setName(event.target.value)}
            placeholder="Production server"
            className={INPUT}
          />
          {createKey.isError && (
            <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
              {createKey.error instanceof Error ? createKey.error.message : "The key could not be created."}
            </p>
          )}
          <div className="mt-5 flex justify-end gap-2">
            <button type="button" className={BUTTON} onClick={() => setCreateOpen(false)}>
              Cancel
            </button>
            <button type="submit" className={PRIMARY_BUTTON} disabled={name.trim() === "" || createKey.isPending}>
              {createKey.isPending ? "Creating…" : "Create key"}
            </button>
          </div>
        </form>
      </Dialog>

      <Dialog open={rolling !== null} title="Roll API key" onClose={() => setRolling(null)}>
        {rolling !== null && (
          <>
            <p className="text-sm text-slate-600 dark:text-slate-400">
              Issue a new secret for <span className="font-medium">{rolling.name}</span> (
              <code className="font-mono text-xs">{rolling.display_prefix}…</code>)? The previous
              secret stops working immediately.
            </p>
            {rollKey.isError && (
              <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
                {rollKey.error instanceof Error ? rollKey.error.message : "The key could not be rolled."}
              </p>
            )}
            <div className="mt-5 flex justify-end gap-2">
              <button type="button" className={BUTTON} onClick={() => setRolling(null)}>
                Cancel
              </button>
              <button
                type="button"
                className={PRIMARY_BUTTON}
                disabled={rollKey.isPending}
                onClick={() => rollKey.mutate(rolling)}
              >
                {rollKey.isPending ? "Rolling…" : "Roll key"}
              </button>
            </div>
          </>
        )}
      </Dialog>

      <Dialog open={revoking !== null} title="Revoke API key" onClose={() => setRevoking(null)}>
        {revoking !== null && (
          <>
            <p className="text-sm text-slate-600 dark:text-slate-400">
              Revoke <span className="font-medium">{revoking.name}</span> (
              <code className="font-mono text-xs">{revoking.display_prefix}…</code>)? Requests using
              this key will fail with 401. This cannot be undone.
            </p>
            {revokeKey.isError && (
              <p role="alert" className="mt-3 rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
                {revokeKey.error instanceof Error ? revokeKey.error.message : "The key could not be revoked."}
              </p>
            )}
            <div className="mt-5 flex justify-end gap-2">
              <button type="button" className={BUTTON} onClick={() => setRevoking(null)}>
                Cancel
              </button>
              <button
                type="button"
                className="rounded-md bg-red-600 px-3 py-1.5 text-sm font-medium text-white outline-none hover:bg-red-700 focus-visible:ring-2 focus-visible:ring-red-500 disabled:opacity-50"
                disabled={revokeKey.isPending}
                onClick={() => revokeKey.mutate(revoking)}
              >
                {revokeKey.isPending ? "Revoking…" : "Revoke key"}
              </button>
            </div>
          </>
        )}
      </Dialog>

      <SecretRevealDialog
        open={revealedSecret !== null}
        title="API key secret"
        secret={revealedSecret}
        onClose={() => setRevealedSecret(null)}
      />
    </section>
  );
}
