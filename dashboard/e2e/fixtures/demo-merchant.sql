-- Test-only demo merchant for the Playwright suite (#102).
--
-- The Wave 3 seed service owns the real, deterministic demo merchant; until it lands, e2e needs a
-- merchant it can sign in as and a chart of accounts the ledger pages can show, so this fixture
-- inserts exactly what MerchantProvisioner plus ChartOfAccounts would, with fixed ids so repeated
-- runs are `ON CONFLICT DO NOTHING` no-ops.
--
-- The password hash is Argon2id (the application's Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8
-- parameters) of `demo-password`, the documented compose default. It is a test fixture, never a
-- credential used anywhere real. `globalSetup` pipes this file into the compose Postgres.

INSERT INTO merchants (id, name, default_api_version)
VALUES ('mch_01jz0e2edem000000000000000', 'Ledgerline Demo', '2027-02-01')
ON CONFLICT (id) DO NOTHING;

INSERT INTO users (id, merchant_id, email, name, role, password_hash)
VALUES ('usr_01jz0e2edem000000000000000', 'mch_01jz0e2edem000000000000000', 'demo@ledgerline.test',
        'Ledgerline Demo', 'owner',
        '$argon2id$v=19$m=16384,t=2,p=1$APkpdxmFHJbda/RnRO+WeQ$JfaKwIWQkblladFx+2BCBfOXgU8NPBc7hCdn3e/0GMU')
ON CONFLICT (id) DO NOTHING;

INSERT INTO accounts (id, merchant_id, code, type, currency, name)
SELECT 'acct_' || substr(md5(c.code || cur.currency), 1, 26),
       'mch_01jz0e2edem000000000000000', c.code, c.type, cur.currency, c.code
FROM (VALUES
        ('merchant_balance', 'LIABILITY'),
        ('processor_receivable', 'ASSET'),
        ('fee_revenue', 'REVENUE'),
        ('processor_cost', 'EXPENSE'),
        ('payout_clearing', 'ASSET'),
        ('fx_position', 'ASSET'),
        ('platform_equity', 'EQUITY'),
        ('holds_contra', 'LIABILITY')
    ) AS c (code, type)
CROSS JOIN (VALUES ('CAD'), ('USD')) AS cur (currency)
ON CONFLICT (merchant_id, code, currency) DO NOTHING;

-- Every account has its balance projection row: LedgerService reads accounts through
-- account_balances, so an account without one is UNKNOWN_ACCOUNT to a posting.
INSERT INTO account_balances (account_id, currency)
SELECT id, currency FROM accounts WHERE merchant_id = 'mch_01jz0e2edem000000000000000'
ON CONFLICT (account_id) DO NOTHING;
