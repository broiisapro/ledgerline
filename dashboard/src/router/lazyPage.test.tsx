import { render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { FOOTER_TEXT } from "../components/AppLayout";
import { PageError } from "../components/PageStates";
import { renderApp, signIn } from "../test/app";
import { expectNoA11yViolations } from "../test/axe";
import { FIND_TIMEOUT, setupUser } from "../test/user";

/** Stands in for the network: the webhooks file is missing, the payouts file waits for the test. */
const files = vi.hoisted(() => {
  let deliver = () => {};
  const payouts = new Promise<void>((resolve) => {
    deliver = resolve;
  });
  return { payouts, deliverPayouts: () => deliver() };
});

vi.mock("../pages/webhooks/WebhooksPage", () => {
  throw new TypeError("Failed to fetch dynamically imported module: /assets/WebhooksPage-old.js");
});

vi.mock("../pages/payouts/PayoutsPage", async (importOriginal) => {
  await files.payouts;
  return importOriginal();
});

describe("pages loaded on demand", () => {
  beforeEach(() => {
    // React and the router log an error that a boundary caught; here it is the expected one.
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("announces a page that is still loading and keeps the focus on the link", async () => {
    renderApp("/payments");
    await signIn();
    const user = setupUser();

    const link = screen.getByRole("link", { name: "Payouts" });
    await user.click(link);

    const main = screen.getByRole("main");
    expect(await within(main).findByText("Loading page…", undefined, FIND_TIMEOUT)).toHaveAttribute("role", "status");
    expect(link).toHaveFocus();
    expect(screen.getByRole("link", { name: "Skip to content" })).toHaveAttribute("href", `#${main.id}`);
    await expectNoA11yViolations();

    files.deliverPayouts();

    expect(await screen.findByRole("heading", { name: "Payouts" }, FIND_TIMEOUT)).toBeInTheDocument();
    expect(screen.queryByText("Loading page…")).not.toBeInTheDocument();
    expect(link).toHaveFocus();
  });

  it("explains a page that failed to load and offers a reload", async () => {
    renderApp("/webhooks");
    await signIn();
    const user = setupUser();

    const alert = await screen.findByRole("alert", undefined, FIND_TIMEOUT);
    expect(within(alert).getByRole("heading", { name: "This page could not be loaded" })).toBeInTheDocument();
    expect(screen.getByRole("main")).toContainElement(alert);
    expect(screen.getByText(FOOTER_TEXT)).toBeInTheDocument();
    await expectNoA11yViolations();

    // jsdom has no navigation, and its own `location.reload` cannot be replaced.
    const reload = vi.fn();
    vi.stubGlobal("location", { href: window.location.href, origin: window.location.origin, reload });
    await user.click(screen.getByRole("button", { name: "Reload page" }));
    expect(reload).toHaveBeenCalledOnce();
  });

  it("leaves the other pages usable after a failed load", async () => {
    renderApp("/webhooks");
    await signIn();
    const user = setupUser();
    await screen.findByRole("heading", { name: "This page could not be loaded" }, FIND_TIMEOUT);

    await user.click(screen.getByRole("link", { name: "Payments" }));

    expect(await screen.findByRole("heading", { name: "Payments" }, FIND_TIMEOUT)).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument(), FIND_TIMEOUT);
  });

  it("does not blame the connection for an error inside a page", () => {
    render(<PageError error={new Error("a bug in the page")} reset={() => undefined} />);

    expect(screen.getByText("Something went wrong!")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Reload page" })).not.toBeInTheDocument();
  });
});
