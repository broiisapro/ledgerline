import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { createMemoryHistory, createRouter, RouterProvider } from "@tanstack/react-router";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";

import { FOOTER_TEXT } from "../../components/AppLayout";
import { navItems, pages } from "../../router/pages";
import { routeTree } from "../../router";

function renderApp(path: string) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createRouter({
    routeTree,
    history: createMemoryHistory({ initialEntries: [path] }),
  });
  return render(
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );
}

async function signIn(): Promise<void> {
  const user = userEvent.setup();
  await user.type(await screen.findByLabelText("Email"), "demo@ledgerline.test");
  await user.type(screen.getByLabelText("Password"), "demo-password");
  await user.click(screen.getByRole("button", { name: "Sign in" }));
  await screen.findByRole("heading", { name: "Payments" });
}

describe("AppLayout and routing", () => {
  it("registers every page through the route glob", () => {
    expect(pages.length).toBeGreaterThanOrEqual(10);
    expect(navItems.map((item) => item.label)).toEqual([
      "Payments",
      "Balances",
      "Ledger explorer",
      "Payouts",
      "Webhooks",
      "API keys",
      "Reconciliation",
      "Simulator",
    ]);
  });

  it("shows the login screen and the simulation footer when signed out", async () => {
    renderApp("/payments");

    expect(await screen.findByRole("heading", { name: "Sign in to Ledgerline" })).toBeInTheDocument();
    expect(screen.getByText(FOOTER_TEXT)).toBeInTheDocument();
    expect(screen.queryByRole("navigation", { name: "Sections" })).not.toBeInTheDocument();
  });

  it("rejects a wrong password with the documented problem detail", async () => {
    renderApp("/payments");
    const user = userEvent.setup();

    await user.type(await screen.findByLabelText("Email"), "demo@ledgerline.test");
    await user.type(screen.getByLabelText("Password"), "wrong-password");
    await user.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("Email or password is incorrect.");
  });

  it("redirects the root route and navigates to a placeholder page", async () => {
    renderApp("/");
    await signIn();

    const nav = screen.getByRole("navigation", { name: "Sections" });
    for (const item of navItems) {
      expect(within(nav).getByRole("link", { name: item.label })).toBeInTheDocument();
    }

    await userEvent.click(within(nav).getByRole("link", { name: "Ledger explorer" }));
    expect(await screen.findByRole("heading", { name: "Ledger explorer" })).toBeInTheDocument();
    expect(screen.getByText(FOOTER_TEXT)).toBeInTheDocument();
  });
});

describe("payments list", () => {
  it("signs in through the mocked cookie flow and renders the first page of intents", async () => {
    renderApp("/payments");
    await signIn();

    const row = await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ });
    expect(within(row).getByText("$100.00")).toBeInTheDocument();
    expect(within(row).getByText("succeeded")).toBeInTheDocument();
    expect(screen.getByText("Page 1")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Previous" })).toBeDisabled();
  });

  it("pages through next_cursor and renders JPY without decimals", async () => {
    renderApp("/payments");
    await signIn();
    const user = userEvent.setup();

    await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ });
    await user.click(screen.getByRole("button", { name: "Next" }));

    const jpyRow = await screen.findByRole("row", { name: /pi_x5ey3x2r1vxpf1drv6v6aftnx4/ });
    expect(within(jpyRow).getByText(/88,000/)).toBeInTheDocument();
    expect(within(jpyRow).queryByText(/88,000\./)).not.toBeInTheDocument();
    expect(screen.queryByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ })).not.toBeInTheDocument();
    expect(screen.getByText("Page 2")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Next" })).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "Previous" }));
    expect(await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ })).toBeInTheDocument();
    expect(screen.getByText("Page 1")).toBeInTheDocument();
  });

  it("filters by status and currency through the contract's query parameters", async () => {
    renderApp("/payments");
    await signIn();
    const user = userEvent.setup();

    await screen.findByRole("row", { name: /pi_gqjynq1k05j6qnnren7z29yr4b/ });

    await user.selectOptions(screen.getByLabelText("Status"), "succeeded");
    await waitFor(() => {
      expect(screen.queryByRole("row", { name: /pi_gqjynq1k05j6qnnren7z29yr4b/ })).not.toBeInTheDocument();
    });
    expect(screen.getByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ })).toBeInTheDocument();
    expect(screen.getByText("Page 1")).toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText("Currency"), "CAD");
    expect(screen.getByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ })).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.queryByRole("row", { name: /pi_tk70ze99cwj132w1jws193rpye/ })).not.toBeInTheDocument();
    });

    await user.selectOptions(screen.getByLabelText("Status"), "failed");
    expect(await screen.findByText("No payment intents match these filters.")).toBeInTheDocument();
  });
});
