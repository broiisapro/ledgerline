import { useState, type ReactNode } from "react";

import { Dialog } from "./Dialog";

/**
 * The reveal-once modal for a freshly created secret. The secret is only rendered while `open`
 * and `secret` are set; every caller clears its own state on close, so the value never lingers in
 * the DOM or React state after the modal closes. `children` is shown below the secret.
 */
export function SecretRevealDialog({
  open,
  title,
  secret,
  onClose,
  children,
}: {
  open: boolean;
  title: string;
  secret: string | null;
  onClose: () => void;
  children?: ReactNode;
}) {
  // The secret that was last copied, rather than a boolean, so the confirmation never survives
  // into the next reveal of a different value.
  const [copiedSecret, setCopiedSecret] = useState<string | null>(null);

  async function copy(): Promise<void> {
    if (secret === null) {
      return;
    }
    try {
      await navigator.clipboard?.writeText(secret);
      setCopiedSecret(secret);
    } catch {
      setCopiedSecret(null);
    }
  }

  return (
    <Dialog open={open} title={title} onClose={onClose}>
      {secret !== null && (
        <>
          <p className="rounded-md bg-amber-50 px-3 py-2 text-sm text-amber-900 dark:bg-amber-950 dark:text-amber-200">
            You won't see this again. Copy it now and store it with your secrets manager.
          </p>
          <div className="mt-3 flex items-start gap-2">
            <code className="min-w-0 flex-1 break-all rounded-md bg-slate-100 px-3 py-2 font-mono text-xs dark:bg-slate-800">
              {secret}
            </code>
            <button
              type="button"
              onClick={() => void copy()}
              className="rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:hover:bg-slate-800"
            >
              Copy
            </button>
          </div>
          {copiedSecret === secret && (
            <p role="status" className="mt-2 text-xs text-emerald-700 dark:text-emerald-300">
              Copied to clipboard.
            </p>
          )}
          {children}
        </>
      )}
    </Dialog>
  );
}
