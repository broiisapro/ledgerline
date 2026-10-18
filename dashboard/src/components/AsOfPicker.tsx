import { useId } from "react";

/**
 * A date-time picker for the API's `as_of` query parameter. The input is a native
 * `datetime-local` control (keyboard accessible and local-time by construction); the chosen
 * instant is echoed as the RFC 3339 UTC string that is actually sent, and Clear returns the page
 * to the current instant.
 */
export function AsOfPicker({ value, onChange }: { value: string; onChange: (value: string) => void }) {
  const inputId = useId();
  const instant = value === "" ? null : new Date(value).toISOString();

  return (
    <div className="flex flex-wrap items-end gap-3">
      <div>
        <label htmlFor={inputId} className="block text-sm font-medium">
          As of
        </label>
        <input
          id={inputId}
          type="datetime-local"
          step="1"
          value={value}
          onChange={(event) => onChange(event.target.value)}
          className="mt-1 block rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
        />
      </div>
      <button
        type="button"
        disabled={value === ""}
        onClick={() => onChange("")}
        className="rounded-md border border-slate-300 px-3 py-1.5 text-sm font-medium outline-none hover:bg-slate-100 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-50 dark:border-slate-700 dark:hover:bg-slate-800"
      >
        Clear
      </button>
      {instant !== null && (
        <p className="text-xs text-slate-500 dark:text-slate-400">
          Sent as <time dateTime={instant} className="font-mono">{instant}</time> (UTC)
        </p>
      )}
    </div>
  );
}
