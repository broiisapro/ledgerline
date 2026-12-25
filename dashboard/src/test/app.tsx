import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { createMemoryHistory, createRouter, RouterProvider } from "@tanstack/react-router";
import { render, screen } from "@testing-library/react";

import { routerOptions } from "../router";
import { FIND_TIMEOUT, setupUser } from "./user";

/** Renders the whole app at `path` against the MSW server from `src/test/setup.ts`. */
export function renderApp(path: string) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createRouter({
    ...routerOptions,
    history: createMemoryHistory({ initialEntries: [path] }),
  });
  const view = render(
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );
  return { ...view, queryClient };
}

/** Signs in through the mocked login form and waits for the signed-in shell. */
export async function signIn(): Promise<void> {
  const user = setupUser();
  await user.type(await screen.findByLabelText("Email", undefined, FIND_TIMEOUT), "demo@ledgerline.test");
  await user.type(screen.getByLabelText("Password"), "demo-password");
  await user.click(screen.getByRole("button", { name: "Sign in" }));
  await screen.findByRole("navigation", { name: "Sections" }, FIND_TIMEOUT);
}
