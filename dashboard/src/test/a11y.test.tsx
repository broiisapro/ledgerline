import { screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { renderApp, signIn } from "./app";
import { expectNoA11yViolations } from "./axe";
import { FIND_TIMEOUT, setupUser } from "./user";

interface PageCase {
  name: string;
  path: string;
  signedIn: boolean;
  ready: () => Promise<unknown>;
}

const pages: PageCase[] = [
  {
    name: "login",
    path: "/payments",
    signedIn: false,
    ready: () => screen.findByRole("heading", { name: "Sign in to Ledgerline" }, FIND_TIMEOUT),
  },
  {
    name: "payments list",
    path: "/payments",
    signedIn: true,
    ready: () => screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT),
  },
  {
    name: "payment detail",
    path: "/payments/pi_12cn5n7129d5cck25fqxdzjrzw",
    signedIn: true,
    ready: () => screen.findByRole("heading", { name: "Timeline" }, FIND_TIMEOUT),
  },
  {
    name: "balances",
    path: "/balances",
    signedIn: true,
    ready: () => screen.findByRole("row", { name: /CAD/ }, FIND_TIMEOUT),
  },
  {
    name: "ledger explorer",
    path: "/ledger",
    signedIn: true,
    ready: () => screen.findByRole("region", { name: "Trial balance" }, FIND_TIMEOUT),
  },
  {
    name: "payouts",
    path: "/payouts",
    signedIn: true,
    ready: () => screen.findByRole("row", { name: /po_5yhdp2e08er1nvtq9r7eh79rsw/ }, FIND_TIMEOUT),
  },
  {
    name: "webhooks",
    path: "/webhooks",
    signedIn: true,
    ready: () => screen.findByRole("region", { name: "Endpoints" }, FIND_TIMEOUT),
  },
  {
    name: "api keys",
    path: "/api-keys",
    signedIn: true,
    ready: () => screen.findByText("Production server", undefined, FIND_TIMEOUT),
  },
  {
    name: "reconciliation",
    path: "/reconciliation",
    signedIn: true,
    ready: () => screen.findByRole("region", { name: "Runs" }, FIND_TIMEOUT),
  },
  {
    name: "simulator",
    path: "/simulator",
    signedIn: true,
    ready: () => screen.findByRole("heading", { name: "Simulator console" }, FIND_TIMEOUT),
  },
];

describe("accessibility", () => {
  it.each(pages)("has no axe violations on the $name page", async (page) => {
    renderApp(page.path);
    if (page.signedIn) {
      await signIn();
    }
    await page.ready();
    await expectNoA11yViolations();
  });

  it("has no axe violations with a dialog open", async () => {
    renderApp("/api-keys");
    await signIn();
    const user = setupUser();

    await screen.findByText("Production server", undefined, FIND_TIMEOUT);
    await user.click(screen.getByRole("button", { name: "Create key" }));
    await screen.findByRole("dialog", { name: "Create API key" }, FIND_TIMEOUT);

    await expectNoA11yViolations();
  });

  it("has no axe violations with the payout detail drawer open", async () => {
    renderApp("/payouts");
    await signIn();
    const user = setupUser();

    const row = await screen.findByRole("row", { name: /po_5yhdp2e08er1nvtq9r7eh79rsw/ }, FIND_TIMEOUT);
    await user.click(within(row).getByRole("button", { name: "View details" }));
    await screen.findByRole("dialog", { name: "Payout detail" }, FIND_TIMEOUT);

    await expectNoA11yViolations();
  });

  it("traps focus in dialogs and restores it on close", async () => {
    renderApp("/payouts");
    await signIn();
    const user = setupUser();

    await screen.findByRole("row", { name: /po_5yhdp2e08er1nvtq9r7eh79rsw/ }, FIND_TIMEOUT);
    const trigger = screen.getByRole("button", { name: "Edit schedule" });
    await user.click(trigger);

    const dialog = await screen.findByRole("dialog", { name: "Payout schedule" }, FIND_TIMEOUT);
    expect(dialog).toContainElement(document.activeElement as HTMLElement);

    // Tab and Shift+Tab stay inside the dialog (focus trap) and wrap at its edges.
    for (let index = 0; index < 8; index += 1) {
      await user.tab();
      expect(dialog).toContainElement(document.activeElement as HTMLElement);
    }
    await user.tab({ shift: true });
    expect(dialog).toContainElement(document.activeElement as HTMLElement);

    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(screen.queryByRole("dialog", { name: "Payout schedule" })).not.toBeInTheDocument();
    }, FIND_TIMEOUT);
    expect(trigger).toHaveFocus();
  });

  it("offers a skip link that targets the main content", async () => {
    renderApp("/payments");
    await signIn();
    const user = setupUser();

    await screen.findByRole("row", { name: /pi_12cn5n7129d5cck25fqxdzjrzw/ }, FIND_TIMEOUT);
    const skip = screen.getByRole("link", { name: "Skip to content" });
    expect(skip).toHaveAttribute("href", "#main");

    await user.tab();
    expect(skip).toHaveFocus();
    expect(document.getElementById("main")).not.toBeNull();
  });
});
