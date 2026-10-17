# Ledgerline

A double-entry ledger and payments API built the way fintech infrastructure teams build them (idempotent, auditable, concurrency-safe), with property-based tests that show the books always balance, plus a merchant dashboard.

**Compliance boundary.** Ledgerline is a simulation. It never touches real card data, real money, or a real payment network. It accepts only a fixed allowlist of documented test card numbers and test payment-method tokens. Any other card number gets a `400` with error code `test_mode_only`. Card numbers are never persisted or logged, only brand and last four digits. Nothing in this project is in PCI DSS scope, and the project makes no claim of PCI compliance.

## Prerequisites

- Homebrew.
- Docker Desktop, running, with **Settings → Advanced → "Allow the default Docker socket to be used"** enabled: the Gradle test suite starts PostgreSQL 17 through Testcontainers.
- Java 25: `brew install --cask temurin@25`.
- Node and secret scanning: `brew install fnm gitleaks`.

## Quickstart

```bash
eval "$(fnm env)" && fnm install && fnm use   # Node 22.23.3, from .node-version
corepack enable                               # pnpm 12.11.2, from packageManager

./gradlew check                               # build, unit and integration tests

pnpm install --frozen-lockfile
pnpm -r test                                  # dashboard and webhook sink
```
