import { useQueryClient } from "@tanstack/react-query";
import { useState, type FormEvent } from "react";

import { api } from "../api/client";
import { sessionQueryKey } from "../auth/session";
import { SlowServerBanner } from "./SlowServerBanner";

/**
 * The dashboard's auth shell. It posts to `/auth/login`, which sets the `ll_session` cookie, then
 * refetches the session query so the shell renders the signed-in navigation.
 */
export function LoginScreen() {
  const queryClient = useQueryClient();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [pending, setPending] = useState(false);

  async function onSubmit(event: FormEvent<HTMLFormElement>): Promise<void> {
    event.preventDefault();
    setPending(true);
    setError(null);
    try {
      const { data, error: problem, response } = await api.POST("/auth/login", {
        body: { email, password },
      });
      if (problem !== undefined || data === undefined) {
        setError(problem?.detail ?? `Sign-in failed with ${response.status}`);
        return;
      }
      await queryClient.invalidateQueries({ queryKey: sessionQueryKey });
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "Sign-in failed");
    } finally {
      setPending(false);
    }
  }

  return (
    <>
      <SlowServerBanner />
      <div className="mx-auto flex w-full max-w-sm flex-1 flex-col justify-center px-6 py-16">
        <h1 className="text-2xl font-semibold tracking-tight">Sign in to Ledgerline</h1>
        <p className="mt-2 text-sm text-slate-600 dark:text-slate-400">
          Merchant dashboard. This is a simulation: no real card data, no real money.
        </p>
        <form className="mt-8 space-y-4" onSubmit={onSubmit} noValidate>
          <div>
            <label className="block text-sm font-medium" htmlFor="email">
              Email
            </label>
            <input
              id="email"
              name="email"
              type="email"
              autoComplete="username"
              required
              value={email}
              onChange={(event) => setEmail(event.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
            />
          </div>
          <div>
            <label className="block text-sm font-medium" htmlFor="password">
              Password
            </label>
            <input
              id="password"
              name="password"
              type="password"
              autoComplete="current-password"
              required
              value={password}
              onChange={(event) => setPassword(event.target.value)}
              className="mt-1 w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow-sm outline-none focus-visible:ring-2 focus-visible:ring-sky-500 dark:border-slate-700 dark:bg-slate-900"
            />
          </div>
          {error !== null && (
            <p role="alert" className="rounded-md bg-red-50 px-3 py-2 text-sm text-red-700 dark:bg-red-950 dark:text-red-300">
              {error}
            </p>
          )}
          <button
            type="submit"
            disabled={pending}
            className="w-full rounded-md bg-slate-900 px-3 py-2 text-sm font-medium text-white shadow-sm outline-none hover:bg-slate-800 focus-visible:ring-2 focus-visible:ring-sky-500 disabled:opacity-60 dark:bg-slate-100 dark:text-slate-900 dark:hover:bg-white"
          >
            {pending ? "Signing in…" : "Sign in"}
          </button>
        </form>
        <p className="mt-6 text-xs text-slate-500 dark:text-slate-400">
          Demo merchant: <code className="font-mono">demo@ledgerline.test</code> with the password from
          <code className="font-mono"> .env</code> (the compose default is <code className="font-mono">demo-password</code>).
        </p>
      </div>
    </>
  );
}
