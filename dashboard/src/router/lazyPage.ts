import { lazyRouteComponent } from "@tanstack/react-router";
import type { ComponentType } from "react";

/** The code of a page could not be loaded; `cause` holds the browser's own error. */
export class PageLoadError extends Error {
  constructor(cause: unknown) {
    super("The code of this page could not be loaded.", { cause });
    this.name = "PageLoadError";
  }
}

/**
 * A route component whose code is a separate file, requested when the page is opened or when a link
 * to it gets the pointer or the focus.
 *
 * On the browser's own import error the router reloads the document without asking. During an outage
 * that would replace the whole dashboard with an error page of the browser or the host, so the
 * failure gets its own type here: `PageError` shows it and leaves the reload to the user.
 */
export function lazyPage(load: () => Promise<ComponentType>) {
  return lazyRouteComponent(async () => {
    try {
      return { default: await load() };
    } catch (cause) {
      throw new PageLoadError(cause);
    }
  });
}
