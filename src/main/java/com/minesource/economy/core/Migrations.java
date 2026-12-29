package com.minesource.economy.core;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/** Versioned schema. Append new arrays to STEPS; never edit shipped ones. */
final class Migrations {
    private Migrations() {}

    private static final String ORDERS = "(id INTEGER PRIMARY KEY AUTOINCREMENT, product TEXT, owner TEXT, owner_name TEXT, side TEXT, price TEXT, pnum REAL, amount INTEGER, filled INTEGER DEFAULT 0, state TEXT, created INTEGER, updated INTEGER)";

    private static final String[][] STEPS = {
        {
            "CREATE TABLE IF NOT EXISTS players(uuid TEXT PRIMARY KEY, name TEXT NOT NULL, first_seen INTEGER, last_seen INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_players_name ON players(name COLLATE NOCASE)",
            "CREATE TABLE IF NOT EXISTS currencies(id TEXT PRIMARY KEY, name TEXT, symbol TEXT, decimals INTEGER, start_balance TEXT, transferable INTEGER, is_default INTEGER, color TEXT)",
            "CREATE TABLE IF NOT EXISTS balances(owner_type TEXT, owner_id TEXT, currency TEXT, amount TEXT NOT NULL, PRIMARY KEY(owner_type, owner_id, currency))",
            "CREATE INDEX IF NOT EXISTS idx_bal_cur ON balances(currency, owner_type)",
            "CREATE TABLE IF NOT EXISTS transactions(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, type TEXT, from_type TEXT, from_id TEXT, to_type TEXT, to_id TEXT, currency TEXT, amount TEXT, fee TEXT, tax TEXT, note TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_tx_ts ON transactions(ts)",
            "CREATE INDEX IF NOT EXISTS idx_tx_from ON transactions(from_id, ts)",
            "CREATE INDEX IF NOT EXISTS idx_tx_to ON transactions(to_id, ts)",
            "CREATE INDEX IF NOT EXISTS idx_tx_type ON transactions(type, ts)",
            "CREATE TABLE IF NOT EXISTS audit(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, actor TEXT, action TEXT, target TEXT, detail TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_audit_ts ON audit(ts)",
            "CREATE TABLE IF NOT EXISTS tax_brackets(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT, currency TEXT, min_amount TEXT, rate TEXT)",
            "CREATE TABLE IF NOT EXISTS tax_exemptions(id INTEGER PRIMARY KEY AUTOINCREMENT, subject TEXT, kind TEXT, note TEXT, UNIQUE(subject, kind))",
            "CREATE TABLE IF NOT EXISTS pending_items(id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, item_data TEXT, amount INTEGER, source TEXT, ts INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_pending_owner ON pending_items(owner)",
            "CREATE TABLE IF NOT EXISTS alerts(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, level TEXT, kind TEXT, message TEXT, ack INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS analytics(ts INTEGER, currency TEXT, supply TEXT, players TEXT, banks TEXT, companies TEXT, treasury TEXT, escrow TEXT, tx_count INTEGER, tx_volume TEXT, accounts INTEGER, PRIMARY KEY(ts, currency))",

            "CREATE TABLE IF NOT EXISTS treasury_budgets(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE, currency TEXT, allocated TEXT, spent TEXT, created INTEGER)",
            "CREATE TABLE IF NOT EXISTS treasury_projects(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, description TEXT, currency TEXT, cost TEXT, payee_type TEXT, payee_id TEXT, creator TEXT, created INTEGER, voting_ends INTEGER, status TEXT, yes_votes INTEGER DEFAULT 0, no_votes INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS treasury_votes(project_id INTEGER, voter TEXT, vote INTEGER, ts INTEGER, PRIMARY KEY(project_id, voter))",
            "CREATE TABLE IF NOT EXISTS subsidies(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, target_type TEXT, target_id TEXT, currency TEXT, amount TEXT, interval_min INTEGER, last_paid INTEGER, active INTEGER DEFAULT 1, budget_id INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS rewards(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, trigger_type TEXT, trigger_key TEXT, currency TEXT, amount TEXT, source TEXT, cooldown_sec INTEGER DEFAULT 0, active INTEGER DEFAULT 1)",
            "CREATE TABLE IF NOT EXISTS reward_cooldowns(reward_id INTEGER, player TEXT, last INTEGER, PRIMARY KEY(reward_id, player))",

            "CREATE TABLE IF NOT EXISTS markets(id TEXT PRIMARY KEY, name TEXT, icon TEXT, currency TEXT, tax_pct TEXT DEFAULT '0', commission_pct TEXT DEFAULT '0', permission TEXT, open_min INTEGER DEFAULT -1, close_min INTEGER DEFAULT -1, days TEXT DEFAULT '', rot_enabled INTEGER DEFAULT 0, rot_size INTEGER DEFAULT 10, rot_interval_min INTEGER DEFAULT 60, last_rot INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1, discount_pct TEXT DEFAULT '0', is_shop INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS market_categories(market TEXT, id TEXT, name TEXT, icon TEXT, sort INTEGER DEFAULT 0, PRIMARY KEY(market, id))",
            "CREATE TABLE IF NOT EXISTS market_products(id INTEGER PRIMARY KEY AUTOINCREMENT, market TEXT, category TEXT, material TEXT, item_data TEXT, name TEXT, buy_price TEXT, sell_price TEXT, stock INTEGER DEFAULT -1, max_stock INTEGER DEFAULT -1, restock_per_hour INTEGER DEFAULT 0, last_restock INTEGER DEFAULT 0, discount_pct TEXT DEFAULT '0', limit_per_player INTEGER DEFAULT 0, limit_hours INTEGER DEFAULT 24, permission TEXT, active INTEGER DEFAULT 1, in_rotation INTEGER DEFAULT 1)",
            "CREATE INDEX IF NOT EXISTS idx_mp_market ON market_products(market, category)",
            "CREATE TABLE IF NOT EXISTS market_limits(product_id INTEGER, player TEXT, window_start INTEGER, count INTEGER, PRIMARY KEY(product_id, player))",

            "CREATE TABLE IF NOT EXISTS auctions(id INTEGER PRIMARY KEY AUTOINCREMENT, seller TEXT, seller_name TEXT, item_data TEXT, material TEXT, item_name TEXT, amount INTEGER, category TEXT, currency TEXT, type TEXT, start_price TEXT, buy_now TEXT, current_bid TEXT, bidder TEXT, bidder_name TEXT, bid_count INTEGER DEFAULT 0, created INTEGER, ends INTEGER, extensions INTEGER DEFAULT 0, state TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_auc_state ON auctions(state, ends)",
            "CREATE INDEX IF NOT EXISTS idx_auc_seller ON auctions(seller, state)",
            "CREATE INDEX IF NOT EXISTS idx_auc_cat ON auctions(state, category)",
            "CREATE TABLE IF NOT EXISTS auction_bids(id INTEGER PRIMARY KEY AUTOINCREMENT, auction_id INTEGER, bidder TEXT, bidder_name TEXT, amount TEXT, ts INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_bids_auc ON auction_bids(auction_id)",
            "CREATE TABLE IF NOT EXISTS auction_favorites(player TEXT, auction_id INTEGER, PRIMARY KEY(player, auction_id))",

            "CREATE TABLE IF NOT EXISTS bazaar_products(id TEXT PRIMARY KEY, name TEXT, material TEXT, category TEXT, currency TEXT, active INTEGER DEFAULT 1)",
            "CREATE TABLE IF NOT EXISTS bazaar_orders" + ORDERS,
            "CREATE INDEX IF NOT EXISTS idx_bzo_book ON bazaar_orders(product, state, side, pnum)",
            "CREATE INDEX IF NOT EXISTS idx_bzo_owner ON bazaar_orders(owner, state)",
            "CREATE TABLE IF NOT EXISTS bazaar_trades(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, product TEXT, buyer TEXT, seller TEXT, price TEXT, qty INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_bzt ON bazaar_trades(product, ts)",

            "CREATE TABLE IF NOT EXISTS traders(id TEXT PRIMARY KEY, name TEXT, permission TEXT, enabled INTEGER DEFAULT 1, icon TEXT)",
            "CREATE TABLE IF NOT EXISTS trader_bindings(npc_key TEXT PRIMARY KEY, trader TEXT)",
            "CREATE TABLE IF NOT EXISTS trader_offers(id INTEGER PRIMARY KEY AUTOINCREMENT, trader TEXT, cost_item TEXT, cost_item_amt INTEGER DEFAULT 0, cost_money TEXT, cost_currency TEXT, res_item TEXT, res_item_amt INTEGER DEFAULT 0, res_money TEXT, res_currency TEXT, max_uses INTEGER DEFAULT 0, global_stock INTEGER DEFAULT -1, enabled INTEGER DEFAULT 1, sort INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS trader_uses(offer_id INTEGER, player TEXT, uses INTEGER, PRIMARY KEY(offer_id, player))",

            "CREATE TABLE IF NOT EXISTS trade_log(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, a TEXT, a_name TEXT, b TEXT, b_name TEXT, a_items TEXT, b_items TEXT, a_money TEXT, b_money TEXT, currency TEXT, status TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_trade_a ON trade_log(a, ts)",
            "CREATE INDEX IF NOT EXISTS idx_trade_b ON trade_log(b, ts)",

            "CREATE TABLE IF NOT EXISTS pshops(id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, owner_name TEXT, name TEXT, description TEXT, icon TEXT, open INTEGER DEFAULT 1, currency TEXT, created INTEGER)",
            "CREATE TABLE IF NOT EXISTS pshop_items(id INTEGER PRIMARY KEY AUTOINCREMENT, shop_id INTEGER, item_data TEXT, material TEXT, item_name TEXT, price TEXT, stock INTEGER, sold INTEGER DEFAULT 0)",
            "CREATE INDEX IF NOT EXISTS idx_psi_shop ON pshop_items(shop_id)",
            "CREATE TABLE IF NOT EXISTS pshop_managers(shop_id INTEGER, uuid TEXT, name TEXT, PRIMARY KEY(shop_id, uuid))",

            "CREATE TABLE IF NOT EXISTS bank_accounts(id TEXT PRIMARY KEY, name TEXT, type TEXT, owner TEXT, currency TEXT, created INTEGER, interest_enabled INTEGER DEFAULT 1)",
            "CREATE TABLE IF NOT EXISTS bank_members(account TEXT, uuid TEXT, name TEXT, role TEXT, PRIMARY KEY(account, uuid))",
            "CREATE INDEX IF NOT EXISTS idx_bm_uuid ON bank_members(uuid)",

            "CREATE TABLE IF NOT EXISTS companies(id TEXT PRIMARY KEY, name TEXT, ticker TEXT UNIQUE, industry TEXT, description TEXT, kind TEXT, ceo TEXT, currency TEXT, total_shares INTEGER, price TEXT, prev_price TEXT, listed INTEGER DEFAULT 0, ipo_remaining INTEGER DEFAULT 0, ipo_price TEXT, auto_div_pct TEXT DEFAULT '0', created INTEGER, icon TEXT, active INTEGER DEFAULT 1)",
            "CREATE TABLE IF NOT EXISTS company_members(company TEXT, uuid TEXT, name TEXT, role TEXT, salary TEXT DEFAULT '0', flags TEXT DEFAULT '', hired INTEGER, PRIMARY KEY(company, uuid))",
            "CREATE INDEX IF NOT EXISTS idx_cm_uuid ON company_members(uuid)",
            "CREATE TABLE IF NOT EXISTS company_products(id INTEGER PRIMARY KEY AUTOINCREMENT, company TEXT, kind TEXT, name TEXT, item_data TEXT, material TEXT, price TEXT, stock INTEGER DEFAULT 0, description TEXT, command TEXT, produce_amount INTEGER DEFAULT 0, produce_interval_min INTEGER DEFAULT 0, produce_cap INTEGER DEFAULT 0, last_produce INTEGER DEFAULT 0, active INTEGER DEFAULT 1)",
            "CREATE TABLE IF NOT EXISTS company_ledger(id INTEGER PRIMARY KEY AUTOINCREMENT, company TEXT, ts INTEGER, kind TEXT, amount TEXT, note TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_cl ON company_ledger(company, ts)",
            "CREATE TABLE IF NOT EXISTS holdings(owner TEXT, company TEXT, shares INTEGER, avg_cost TEXT, PRIMARY KEY(owner, company))",
            "CREATE TABLE IF NOT EXISTS stock_orders" + ORDERS,
            "CREATE INDEX IF NOT EXISTS idx_sto_book ON stock_orders(product, state, side, pnum)",
            "CREATE INDEX IF NOT EXISTS idx_sto_owner ON stock_orders(owner, state)",
            "CREATE TABLE IF NOT EXISTS stock_trades(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, company TEXT, buyer TEXT, seller TEXT, price TEXT, qty INTEGER)",
            "CREATE INDEX IF NOT EXISTS idx_stt ON stock_trades(company, ts)",
            "CREATE TABLE IF NOT EXISTS stock_history(company TEXT, ts INTEGER, price TEXT, volume INTEGER, PRIMARY KEY(company, ts))",
            "CREATE TABLE IF NOT EXISTS stock_index(ts INTEGER PRIMARY KEY, value TEXT, volume INTEGER)",
            "CREATE TABLE IF NOT EXISTS dividends(id INTEGER PRIMARY KEY AUTOINCREMENT, company TEXT, ts INTEGER, per_share TEXT, total TEXT, holders INTEGER)",
            "CREATE TABLE IF NOT EXISTS payroll_log(id INTEGER PRIMARY KEY AUTOINCREMENT, company TEXT, ts INTEGER, paid TEXT, unpaid TEXT, employees INTEGER)"
        },
        {
            "CREATE TABLE IF NOT EXISTS notifications(id INTEGER PRIMARY KEY AUTOINCREMENT, uuid TEXT, ts INTEGER, key TEXT, args TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_notif_uuid ON notifications(uuid)"
        },
        {
            "ALTER TABLE traders ADD COLUMN ui TEXT DEFAULT 'AUTO'",
            "ALTER TABLE trader_offers ADD COLUMN cost_item2 TEXT",
            "ALTER TABLE trader_offers ADD COLUMN cost_item2_amt INTEGER DEFAULT 0",
            "ALTER TABLE trader_offers ADD COLUMN cooldown_sec INTEGER DEFAULT 0",
            "ALTER TABLE trader_offers ADD COLUMN permission TEXT",
            "ALTER TABLE trader_offers ADD COLUMN command TEXT",
            "ALTER TABLE trader_uses ADD COLUMN last_use INTEGER DEFAULT 0"
        },
        {
            "CREATE TABLE IF NOT EXISTS vault_items(owner TEXT NOT NULL, page INTEGER NOT NULL, slot INTEGER NOT NULL, item_data TEXT NOT NULL, PRIMARY KEY(owner, page, slot))",
            "CREATE TABLE IF NOT EXISTS vault_pages(owner TEXT NOT NULL, page INTEGER NOT NULL, ts INTEGER, PRIMARY KEY(owner, page))",
            "CREATE TABLE IF NOT EXISTS showcases(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE, world TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, yaw REAL DEFAULT 0, "
                    + "source TEXT NOT NULL DEFAULT 'AUCTION', market TEXT, product_ids TEXT, category TEXT, auction_type TEXT DEFAULT 'ALL', rotate_sec INTEGER DEFAULT 60, label INTEGER DEFAULT 1, enabled INTEGER DEFAULT 1, created INTEGER, creator TEXT)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_showcase_pos ON showcases(world, x, y, z)"
        },
        {
            "ALTER TABLE pending_items ADD COLUMN delivery_key TEXT",
            "ALTER TABLE pending_items ADD COLUMN claim_token TEXT",
            "ALTER TABLE pending_items ADD COLUMN claim_amount INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE pending_items ADD COLUMN claim_baseline INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE pending_items ADD COLUMN claimed_at INTEGER NOT NULL DEFAULT 0",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_pending_delivery_key ON pending_items(delivery_key) WHERE delivery_key IS NOT NULL",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_pending_claim_token ON pending_items(claim_token) WHERE claim_token IS NOT NULL",
            "CREATE TABLE IF NOT EXISTS mailbox_receipts(operation_id TEXT PRIMARY KEY, owner TEXT NOT NULL, payload_hash TEXT NOT NULL, amount INTEGER NOT NULL, source TEXT NOT NULL, created INTEGER NOT NULL)"
        },
        {
            "CREATE TABLE IF NOT EXISTS item_operations(operation_id TEXT PRIMARY KEY, owner TEXT NOT NULL, payload_hash TEXT NOT NULL, amount INTEGER NOT NULL, baseline INTEGER NOT NULL, source TEXT NOT NULL, state TEXT NOT NULL, created INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS idx_item_operations_owner_state ON item_operations(owner,state)"
        },
        {
            "ALTER TABLE companies ADD COLUMN distributable_profit TEXT NOT NULL DEFAULT '0'",
            "UPDATE bank_accounts SET interest_enabled=0",
            "CREATE TABLE IF NOT EXISTS bank_interest_runs(account TEXT NOT NULL, period_key INTEGER NOT NULL, currency TEXT NOT NULL, amount TEXT NOT NULL DEFAULT '0', ts INTEGER NOT NULL, PRIMARY KEY(account, period_key))",
            "CREATE INDEX IF NOT EXISTS idx_bank_interest_runs_period ON bank_interest_runs(period_key)"
        },
        {
            "CREATE TABLE IF NOT EXISTS economic_operations(operation_id TEXT PRIMARY KEY, kind TEXT NOT NULL, fingerprint TEXT NOT NULL, state TEXT NOT NULL CHECK(state IN ('PENDING','COMMITTED')), result TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, completed_at INTEGER NOT NULL DEFAULT 0)",
            "ALTER TABLE transactions ADD COLUMN operation_id TEXT REFERENCES economic_operations(operation_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_tx_operation_id ON transactions(operation_id) WHERE operation_id IS NOT NULL",
            "ALTER TABLE trade_log ADD COLUMN operation_id TEXT REFERENCES economic_operations(operation_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_trade_log_operation ON trade_log(operation_id) WHERE operation_id IS NOT NULL",
            "ALTER TABLE auctions ADD COLUMN operation_id TEXT REFERENCES economic_operations(operation_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_auction_operation ON auctions(operation_id) WHERE operation_id IS NOT NULL",
            "ALTER TABLE pending_items ADD COLUMN quarantined INTEGER NOT NULL DEFAULT 0 CHECK(quarantined IN (0,1))",
            "ALTER TABLE pending_items ADD COLUMN quarantine_reason TEXT NOT NULL DEFAULT ''",
            "CREATE INDEX IF NOT EXISTS idx_pending_claimable ON pending_items(owner,quarantined,claim_token,id)",
            "CREATE TABLE IF NOT EXISTS mailbox_quarantine(id INTEGER PRIMARY KEY AUTOINCREMENT, pending_item_id INTEGER NOT NULL UNIQUE, owner TEXT NOT NULL, payload_hash TEXT NOT NULL, source TEXT NOT NULL, reason TEXT NOT NULL, detected_at INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'OPEN', resolved_at INTEGER, FOREIGN KEY(pending_item_id) REFERENCES pending_items(id) ON DELETE RESTRICT)",
            "CREATE INDEX IF NOT EXISTS idx_mailbox_quarantine_status ON mailbox_quarantine(status,detected_at)",
            "CREATE TABLE IF NOT EXISTS escrow_audit_findings(account TEXT NOT NULL,currency TEXT NOT NULL,expected TEXT NOT NULL,actual TEXT NOT NULL,delta TEXT NOT NULL,first_seen INTEGER NOT NULL,last_seen INTEGER NOT NULL,active INTEGER NOT NULL DEFAULT 1 CHECK(active IN (0,1)),PRIMARY KEY(account,currency))",
            "CREATE TABLE IF NOT EXISTS economy_integrity_findings(finding_key TEXT PRIMARY KEY,relationship TEXT NOT NULL,detail TEXT NOT NULL,first_seen INTEGER NOT NULL,last_seen INTEGER NOT NULL,resolved_at INTEGER)",
            "CREATE TRIGGER IF NOT EXISTS trg_auction_bids_parent_insert BEFORE INSERT ON auction_bids WHEN NOT EXISTS(SELECT 1 FROM auctions WHERE id=NEW.auction_id) BEGIN SELECT RAISE(ABORT,'fk_auction_bids_auction'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_auction_bids_parent_update BEFORE UPDATE OF auction_id ON auction_bids WHEN NOT EXISTS(SELECT 1 FROM auctions WHERE id=NEW.auction_id) BEGIN SELECT RAISE(ABORT,'fk_auction_bids_auction'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_auction_favorites_parent_insert BEFORE INSERT ON auction_favorites WHEN NOT EXISTS(SELECT 1 FROM auctions WHERE id=NEW.auction_id) BEGIN SELECT RAISE(ABORT,'fk_auction_favorites_auction'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_auction_favorites_parent_update BEFORE UPDATE OF auction_id ON auction_favorites WHEN NOT EXISTS(SELECT 1 FROM auctions WHERE id=NEW.auction_id) BEGIN SELECT RAISE(ABORT,'fk_auction_favorites_auction'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bazaar_orders_parent_insert BEFORE INSERT ON bazaar_orders WHEN NOT EXISTS(SELECT 1 FROM bazaar_products WHERE id=NEW.product) BEGIN SELECT RAISE(ABORT,'fk_bazaar_orders_product'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bazaar_orders_parent_update BEFORE UPDATE OF product ON bazaar_orders WHEN NOT EXISTS(SELECT 1 FROM bazaar_products WHERE id=NEW.product) BEGIN SELECT RAISE(ABORT,'fk_bazaar_orders_product'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_orders_parent_insert BEFORE INSERT ON stock_orders WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.product) BEGIN SELECT RAISE(ABORT,'fk_stock_orders_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_orders_parent_update BEFORE UPDATE OF product ON stock_orders WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.product) BEGIN SELECT RAISE(ABORT,'fk_stock_orders_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_pshop_items_parent_insert BEFORE INSERT ON pshop_items WHEN NOT EXISTS(SELECT 1 FROM pshops WHERE id=NEW.shop_id) BEGIN SELECT RAISE(ABORT,'fk_pshop_items_shop'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_pshop_items_parent_update BEFORE UPDATE OF shop_id ON pshop_items WHEN NOT EXISTS(SELECT 1 FROM pshops WHERE id=NEW.shop_id) BEGIN SELECT RAISE(ABORT,'fk_pshop_items_shop'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_pshop_managers_parent_insert BEFORE INSERT ON pshop_managers WHEN NOT EXISTS(SELECT 1 FROM pshops WHERE id=NEW.shop_id) BEGIN SELECT RAISE(ABORT,'fk_pshop_managers_shop'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_pshop_managers_parent_update BEFORE UPDATE OF shop_id ON pshop_managers WHEN NOT EXISTS(SELECT 1 FROM pshops WHERE id=NEW.shop_id) BEGIN SELECT RAISE(ABORT,'fk_pshop_managers_shop'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_market_limits_parent_insert BEFORE INSERT ON market_limits WHEN NOT EXISTS(SELECT 1 FROM market_products WHERE id=NEW.product_id) BEGIN SELECT RAISE(ABORT,'fk_market_limits_product'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_market_limits_parent_update BEFORE UPDATE OF product_id ON market_limits WHEN NOT EXISTS(SELECT 1 FROM market_products WHERE id=NEW.product_id) BEGIN SELECT RAISE(ABORT,'fk_market_limits_product'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_market_products_parent_insert BEFORE INSERT ON market_products WHEN NOT EXISTS(SELECT 1 FROM markets WHERE id=NEW.market) BEGIN SELECT RAISE(ABORT,'fk_market_products_market'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_market_products_parent_update BEFORE UPDATE OF market ON market_products WHEN NOT EXISTS(SELECT 1 FROM markets WHERE id=NEW.market) BEGIN SELECT RAISE(ABORT,'fk_market_products_market'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_market_categories_parent_insert BEFORE INSERT ON market_categories WHEN NOT EXISTS(SELECT 1 FROM markets WHERE id=NEW.market) BEGIN SELECT RAISE(ABORT,'fk_market_categories_market'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_market_categories_parent_update BEFORE UPDATE OF market ON market_categories WHEN NOT EXISTS(SELECT 1 FROM markets WHERE id=NEW.market) BEGIN SELECT RAISE(ABORT,'fk_market_categories_market'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_trader_uses_parent_insert BEFORE INSERT ON trader_uses WHEN NOT EXISTS(SELECT 1 FROM trader_offers WHERE id=NEW.offer_id) BEGIN SELECT RAISE(ABORT,'fk_trader_uses_offer'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_trader_uses_parent_update BEFORE UPDATE OF offer_id ON trader_uses WHEN NOT EXISTS(SELECT 1 FROM trader_offers WHERE id=NEW.offer_id) BEGIN SELECT RAISE(ABORT,'fk_trader_uses_offer'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_markets_restrict_delete BEFORE DELETE ON markets WHEN EXISTS(SELECT 1 FROM market_products WHERE market=OLD.id) OR EXISTS(SELECT 1 FROM market_categories WHERE market=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_markets_restrict'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_market_products_restrict_delete BEFORE DELETE ON market_products WHEN EXISTS(SELECT 1 FROM market_limits WHERE product_id=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_market_products_restrict'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_pshops_restrict_delete BEFORE DELETE ON pshops WHEN EXISTS(SELECT 1 FROM pshop_items WHERE shop_id=OLD.id) OR EXISTS(SELECT 1 FROM pshop_managers WHERE shop_id=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_pshops_restrict'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_trader_offers_restrict_delete BEFORE DELETE ON trader_offers WHEN EXISTS(SELECT 1 FROM trader_uses WHERE offer_id=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_trader_offers_restrict'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bank_members_parent_insert BEFORE INSERT ON bank_members WHEN NOT EXISTS(SELECT 1 FROM bank_accounts WHERE id=NEW.account) BEGIN SELECT RAISE(ABORT,'fk_bank_members_account'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bank_members_parent_update BEFORE UPDATE OF account ON bank_members WHEN NOT EXISTS(SELECT 1 FROM bank_accounts WHERE id=NEW.account) BEGIN SELECT RAISE(ABORT,'fk_bank_members_account'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bank_accounts_restrict_delete BEFORE DELETE ON bank_accounts WHEN EXISTS(SELECT 1 FROM bank_members WHERE account=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_bank_accounts_restrict'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_trader_bindings_parent_insert BEFORE INSERT ON trader_bindings WHEN NOT EXISTS(SELECT 1 FROM traders WHERE id=NEW.trader) BEGIN SELECT RAISE(ABORT,'fk_trader_bindings_trader'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_trader_bindings_parent_update BEFORE UPDATE OF trader ON trader_bindings WHEN NOT EXISTS(SELECT 1 FROM traders WHERE id=NEW.trader) BEGIN SELECT RAISE(ABORT,'fk_trader_bindings_trader'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_trader_offers_parent_insert BEFORE INSERT ON trader_offers WHEN NOT EXISTS(SELECT 1 FROM traders WHERE id=NEW.trader) BEGIN SELECT RAISE(ABORT,'fk_trader_offers_trader'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_trader_offers_parent_update BEFORE UPDATE OF trader ON trader_offers WHEN NOT EXISTS(SELECT 1 FROM traders WHERE id=NEW.trader) BEGIN SELECT RAISE(ABORT,'fk_trader_offers_trader'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_traders_restrict_delete BEFORE DELETE ON traders WHEN EXISTS(SELECT 1 FROM trader_offers WHERE trader=OLD.id) OR EXISTS(SELECT 1 FROM trader_bindings WHERE trader=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_traders_restrict'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_members_parent_insert BEFORE INSERT ON company_members WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_company_members_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_members_parent_update BEFORE UPDATE OF company ON company_members WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_company_members_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_products_parent_insert BEFORE INSERT ON company_products WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_company_products_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_products_parent_update BEFORE UPDATE OF company ON company_products WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_company_products_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_ledger_parent_insert BEFORE INSERT ON company_ledger WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_company_ledger_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_ledger_parent_update BEFORE UPDATE OF company ON company_ledger WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_company_ledger_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_holdings_parent_insert BEFORE INSERT ON holdings WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_holdings_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_holdings_parent_update BEFORE UPDATE OF company ON holdings WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_holdings_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_trades_parent_insert BEFORE INSERT ON stock_trades WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_stock_trades_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_trades_parent_update BEFORE UPDATE OF company ON stock_trades WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_stock_trades_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_history_parent_insert BEFORE INSERT ON stock_history WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_stock_history_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_history_parent_update BEFORE UPDATE OF company ON stock_history WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_stock_history_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_dividends_parent_insert BEFORE INSERT ON dividends WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_dividends_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_dividends_parent_update BEFORE UPDATE OF company ON dividends WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_dividends_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_payroll_log_parent_insert BEFORE INSERT ON payroll_log WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_payroll_log_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_payroll_log_parent_update BEFORE UPDATE OF company ON payroll_log WHEN NOT EXISTS(SELECT 1 FROM companies WHERE id=NEW.company) BEGIN SELECT RAISE(ABORT,'fk_payroll_log_company'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_companies_restrict_delete BEFORE DELETE ON companies WHEN EXISTS(SELECT 1 FROM company_members WHERE company=OLD.id) OR EXISTS(SELECT 1 FROM company_products WHERE company=OLD.id) OR EXISTS(SELECT 1 FROM company_ledger WHERE company=OLD.id) OR EXISTS(SELECT 1 FROM holdings WHERE company=OLD.id) OR EXISTS(SELECT 1 FROM stock_trades WHERE company=OLD.id) OR EXISTS(SELECT 1 FROM stock_history WHERE company=OLD.id) OR EXISTS(SELECT 1 FROM dividends WHERE company=OLD.id) OR EXISTS(SELECT 1 FROM payroll_log WHERE company=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_companies_restrict'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_reward_cooldowns_parent_insert BEFORE INSERT ON reward_cooldowns WHEN NOT EXISTS(SELECT 1 FROM rewards WHERE id=NEW.reward_id) BEGIN SELECT RAISE(ABORT,'fk_reward_cooldowns_reward'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_reward_cooldowns_parent_update BEFORE UPDATE OF reward_id ON reward_cooldowns WHEN NOT EXISTS(SELECT 1 FROM rewards WHERE id=NEW.reward_id) BEGIN SELECT RAISE(ABORT,'fk_reward_cooldowns_reward'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_rewards_restrict_delete BEFORE DELETE ON rewards WHEN EXISTS(SELECT 1 FROM reward_cooldowns WHERE reward_id=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_rewards_restrict'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_treasury_votes_parent_insert BEFORE INSERT ON treasury_votes WHEN NOT EXISTS(SELECT 1 FROM treasury_projects WHERE id=NEW.project_id) BEGIN SELECT RAISE(ABORT,'fk_treasury_votes_project'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_treasury_votes_parent_update BEFORE UPDATE OF project_id ON treasury_votes WHEN NOT EXISTS(SELECT 1 FROM treasury_projects WHERE id=NEW.project_id) BEGIN SELECT RAISE(ABORT,'fk_treasury_votes_project'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_subsidies_budget_parent_insert BEFORE INSERT ON subsidies WHEN NEW.budget_id>0 AND NOT EXISTS(SELECT 1 FROM treasury_budgets WHERE id=NEW.budget_id) BEGIN SELECT RAISE(ABORT,'fk_subsidies_budget'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_subsidies_budget_parent_update BEFORE UPDATE OF budget_id ON subsidies WHEN NEW.budget_id>0 AND NOT EXISTS(SELECT 1 FROM treasury_budgets WHERE id=NEW.budget_id) BEGIN SELECT RAISE(ABORT,'fk_subsidies_budget'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_treasury_budgets_restrict_delete BEFORE DELETE ON treasury_budgets WHEN EXISTS(SELECT 1 FROM subsidies WHERE budget_id=OLD.id) BEGIN SELECT RAISE(ABORT,'fk_treasury_budgets_restrict'); END"
        
        },
        {
            "CREATE INDEX IF NOT EXISTS idx_economic_operations_state_created ON economic_operations(state,created)",
            "CREATE INDEX IF NOT EXISTS idx_auction_favorites_auction ON auction_favorites(auction_id)",
            "CREATE INDEX IF NOT EXISTS idx_trader_bindings_trader ON trader_bindings(trader)",
            "CREATE INDEX IF NOT EXISTS idx_trader_offers_trader ON trader_offers(trader)",
            "CREATE INDEX IF NOT EXISTS idx_company_products_company ON company_products(company)",
            "CREATE INDEX IF NOT EXISTS idx_holdings_company ON holdings(company)",
            "CREATE INDEX IF NOT EXISTS idx_dividends_company ON dividends(company)",
            "CREATE INDEX IF NOT EXISTS idx_payroll_company ON payroll_log(company)",
            "CREATE INDEX IF NOT EXISTS idx_subsidies_budget ON subsidies(budget_id)"
        },
        {
            "ALTER TABLE auction_bids ADD COLUMN operation_id TEXT REFERENCES economic_operations(operation_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_auction_bid_operation ON auction_bids(operation_id) WHERE operation_id IS NOT NULL"
        },
        {
            "ALTER TABLE dividends ADD COLUMN operation_id TEXT REFERENCES economic_operations(operation_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_dividend_operation ON dividends(operation_id) WHERE operation_id IS NOT NULL",
            "ALTER TABLE stock_trades ADD COLUMN operation_id TEXT REFERENCES economic_operations(operation_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_stock_trade_operation ON stock_trades(operation_id) WHERE operation_id IS NOT NULL"
        },
        {
            "ALTER TABLE payroll_log ADD COLUMN operation_id TEXT REFERENCES economic_operations(operation_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_payroll_log_operation ON payroll_log(operation_id) WHERE operation_id IS NOT NULL"
        },
        {
            "CREATE TABLE company_service_deliveries(id INTEGER PRIMARY KEY AUTOINCREMENT, operation_id TEXT NOT NULL REFERENCES economic_operations(operation_id), sequence INTEGER NOT NULL, player TEXT NOT NULL, command TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'PENDING' CHECK(state IN ('PENDING','DELIVERED')), attempts INTEGER NOT NULL DEFAULT 0, next_attempt INTEGER NOT NULL DEFAULT 0, last_error TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, delivered_at INTEGER, UNIQUE(operation_id,sequence))",
            "CREATE INDEX idx_company_service_pending ON company_service_deliveries(state,next_attempt,id)"
        },
        {
            "ALTER TABLE company_products ADD COLUMN stock_cost TEXT NOT NULL DEFAULT '0'"
        },
        {
            "CREATE TABLE company_inventory_ledger(id INTEGER PRIMARY KEY AUTOINCREMENT, company TEXT NOT NULL REFERENCES companies(id), product_id INTEGER NOT NULL REFERENCES company_products(id), ts INTEGER NOT NULL, kind TEXT NOT NULL CHECK(kind IN ('PURCHASE','CONTRIBUTION','PRODUCTION','COGS','TRANSFER_OUT')), quantity INTEGER NOT NULL, total_cost TEXT NOT NULL, operation_id TEXT)",
            "CREATE INDEX idx_company_inventory_product ON company_inventory_ledger(product_id,id)",
            "CREATE UNIQUE INDEX idx_company_inventory_operation ON company_inventory_ledger(product_id,kind,operation_id) WHERE operation_id IS NOT NULL",
            "INSERT INTO company_inventory_ledger(company,product_id,ts,kind,quantity,total_cost) SELECT company,id,0,'CONTRIBUTION',stock,'0' FROM company_products WHERE kind='PRODUCT' AND stock>0"
        },
        {
            "ALTER TABLE company_products ADD COLUMN produce_cost TEXT NOT NULL DEFAULT '0'"
        },
        {
            "ALTER TABLE company_products ADD COLUMN stock_cost_known INTEGER NOT NULL DEFAULT 0"
        },
        {
            "UPDATE company_ledger SET kind='LEGACY_SALE' WHERE kind='SALE'",
            "UPDATE company_ledger SET kind='LEGACY_FEE' WHERE kind='TAX'"
        },
        {
            "ALTER TABLE companies ADD COLUMN legacy_distributable_profit TEXT NOT NULL DEFAULT '0'",
            "UPDATE companies SET legacy_distributable_profit=distributable_profit,distributable_profit='0' WHERE CAST(distributable_profit AS NUMERIC)>0"
        },
        {
            "CREATE TRIGGER IF NOT EXISTS trg_balances_non_system_nonnegative_insert BEFORE INSERT ON balances "
                    + "WHEN NEW.owner_type<>'SYSTEM' AND CAST(NEW.amount AS REAL)<0 "
                    + "BEGIN SELECT RAISE(ABORT,'negative_non_system_balance'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_balances_non_system_nonnegative_update BEFORE UPDATE OF amount,owner_type ON balances "
                    + "WHEN NEW.owner_type<>'SYSTEM' AND CAST(NEW.amount AS REAL)<0 "
                    + "BEGIN SELECT RAISE(ABORT,'negative_non_system_balance'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_holdings_nonnegative_insert BEFORE INSERT ON holdings WHEN NEW.shares<0 "
                    + "BEGIN SELECT RAISE(ABORT,'negative_share_holding'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_holdings_nonnegative_update BEFORE UPDATE OF shares ON holdings WHEN NEW.shares<0 "
                    + "BEGIN SELECT RAISE(ABORT,'negative_share_holding'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_companies_share_supply_insert BEFORE INSERT ON companies "
                    + "WHEN NEW.total_shares<0 OR NEW.ipo_remaining<0 OR NEW.ipo_remaining>NEW.total_shares "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_company_share_supply'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_companies_share_supply_update BEFORE UPDATE OF total_shares,ipo_remaining ON companies "
                    + "WHEN NEW.total_shares<0 OR NEW.ipo_remaining<0 OR NEW.ipo_remaining>NEW.total_shares "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_company_share_supply'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_orders_valid_insert BEFORE INSERT ON stock_orders "
                    + "WHEN NEW.side NOT IN ('BUY','SELL') OR NEW.state NOT IN ('OPEN','DONE','CANCELLED') "
                    + "OR NEW.amount<=0 OR NEW.amount>10000000 OR NEW.filled<0 OR NEW.filled>NEW.amount "
                    + "OR NEW.price IS NULL OR CAST(NEW.price AS REAL)<=0 "
                    + "OR (NEW.state='OPEN' AND NEW.filled>=NEW.amount) "
                    + "OR (NEW.state='DONE' AND NEW.filled<>NEW.amount) "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_stock_order'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_orders_valid_update BEFORE UPDATE OF side,state,amount,filled,price ON stock_orders "
                    + "WHEN NEW.side NOT IN ('BUY','SELL') OR NEW.state NOT IN ('OPEN','DONE','CANCELLED') "
                    + "OR NEW.amount<=0 OR NEW.amount>10000000 OR NEW.filled<0 OR NEW.filled>NEW.amount "
                    + "OR NEW.price IS NULL OR CAST(NEW.price AS REAL)<=0 "
                    + "OR (NEW.state='OPEN' AND NEW.filled>=NEW.amount) "
                    + "OR (NEW.state='DONE' AND NEW.filled<>NEW.amount) "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_stock_order'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bazaar_orders_valid_insert BEFORE INSERT ON bazaar_orders "
                    + "WHEN NEW.side NOT IN ('BUY','SELL') OR NEW.state NOT IN ('OPEN','DONE','CANCELLED') "
                    + "OR NEW.amount<=0 OR NEW.amount>10000000 OR NEW.filled<0 OR NEW.filled>NEW.amount "
                    + "OR NEW.price IS NULL OR CAST(NEW.price AS REAL)<=0 "
                    + "OR (NEW.state='OPEN' AND NEW.filled>=NEW.amount) "
                    + "OR (NEW.state='DONE' AND NEW.filled<>NEW.amount) "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_bazaar_order'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bazaar_orders_valid_update BEFORE UPDATE OF side,state,amount,filled,price ON bazaar_orders "
                    + "WHEN NEW.side NOT IN ('BUY','SELL') OR NEW.state NOT IN ('OPEN','DONE','CANCELLED') "
                    + "OR NEW.amount<=0 OR NEW.amount>10000000 OR NEW.filled<0 OR NEW.filled>NEW.amount "
                    + "OR NEW.price IS NULL OR CAST(NEW.price AS REAL)<=0 "
                    + "OR (NEW.state='OPEN' AND NEW.filled>=NEW.amount) "
                    + "OR (NEW.state='DONE' AND NEW.filled<>NEW.amount) "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_bazaar_order'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_transactions_positive_insert BEFORE INSERT ON transactions "
                    + "WHEN CAST(NEW.amount AS REAL)<=0 OR CAST(COALESCE(NEW.fee,'0') AS REAL)<0 OR CAST(COALESCE(NEW.tax,'0') AS REAL)<0 "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_transaction_amount'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_mailbox_receipts_positive_insert BEFORE INSERT ON mailbox_receipts WHEN NEW.amount<=0 "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_mailbox_receipt'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_item_operations_valid_insert BEFORE INSERT ON item_operations "
                    + "WHEN NEW.amount<=0 OR NEW.baseline<NEW.amount OR NEW.state NOT IN ('COMMITTED','REFUNDED') "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_item_operation'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_item_operations_valid_update BEFORE UPDATE OF amount,baseline,state ON item_operations "
                    + "WHEN NEW.amount<=0 OR NEW.baseline<NEW.amount OR NEW.state NOT IN ('COMMITTED','REFUNDED') "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_item_operation'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_inventory_positive_insert BEFORE INSERT ON company_inventory_ledger "
                    + "WHEN NEW.quantity<=0 OR CAST(NEW.total_cost AS REAL)<0 AND NEW.kind IN ('PURCHASE','CONTRIBUTION','PRODUCTION') "
                    + "OR CAST(NEW.total_cost AS REAL)>0 AND NEW.kind IN ('COGS','TRANSFER_OUT') "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_company_inventory_movement'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_stock_trades_positive_insert BEFORE INSERT ON stock_trades WHEN NEW.qty<=0 "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_stock_trade_quantity'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bazaar_trades_positive_insert BEFORE INSERT ON bazaar_trades WHEN NEW.qty<=0 "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_bazaar_trade_quantity'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_auction_bids_positive_insert BEFORE INSERT ON auction_bids WHEN CAST(NEW.amount AS REAL)<=0 "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_auction_bid_amount'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bank_interest_runs_valid_insert BEFORE INSERT ON bank_interest_runs "
                    + "WHEN NEW.period_key<0 OR CAST(NEW.amount AS REAL)<=0 OR NEW.operation_id IS NULL OR trim(NEW.operation_id)='' "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_bank_interest_receipt'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_service_deliveries_valid_insert BEFORE INSERT ON company_service_deliveries "
                    + "WHEN NEW.sequence<=0 OR NEW.attempts<0 OR NEW.next_attempt<0 OR NEW.command IS NULL OR trim(NEW.command)='' "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_company_service_delivery'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_company_service_deliveries_valid_update BEFORE UPDATE OF sequence,attempts,next_attempt,command,state ON company_service_deliveries "
                    + "WHEN NEW.sequence<=0 OR NEW.attempts<0 OR NEW.next_attempt<0 OR NEW.command IS NULL OR trim(NEW.command)='' "
                    + "OR NEW.state NOT IN ('PENDING','DELIVERED') "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_company_service_delivery'); END"
        },
        {
            // The receipt column is added in a new version; never rewrite shipped migrations.
            "ALTER TABLE bank_interest_runs ADD COLUMN operation_id TEXT REFERENCES economic_operations(operation_id)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_bank_interest_operation ON bank_interest_runs(operation_id) WHERE operation_id IS NOT NULL"
        },
        {
            // Durable receipts are append-only tombstones. A linked transaction must be
            // written while its receipt is pending, in the same SQLite transaction.
            "CREATE TRIGGER IF NOT EXISTS trg_economic_operations_valid_insert BEFORE INSERT ON economic_operations "
                    + "WHEN NEW.operation_id IS NULL OR trim(NEW.operation_id)='' OR length(NEW.operation_id)>128 "
                    + "OR NEW.kind IS NULL OR trim(NEW.kind)='' OR length(NEW.kind)>64 OR NEW.kind GLOB '*[^A-Z0-9_]*' "
                    + "OR NEW.fingerprint IS NULL OR length(NEW.fingerprint)<>64 OR NEW.fingerprint GLOB '*[^0-9a-f]*' "
                    + "OR NEW.state<>'PENDING' OR NEW.result<>'' OR NEW.completed_at<>0 "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_economic_operation_receipt'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_economic_operations_valid_update BEFORE UPDATE ON economic_operations "
                    + "WHEN OLD.state<>'PENDING' OR NEW.state<>'COMMITTED' "
                    + "OR NEW.operation_id<>OLD.operation_id OR NEW.kind<>OLD.kind "
                    + "OR NEW.fingerprint<>OLD.fingerprint OR NEW.created<>OLD.created "
                    + "OR NEW.completed_at<=0 OR length(NEW.result)>4096 "
                    + "BEGIN SELECT RAISE(ABORT,'economic_operation_receipt_immutable'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_economic_operations_no_delete BEFORE DELETE ON economic_operations "
                    + "BEGIN SELECT RAISE(ABORT,'economic_operation_receipts_are_permanent'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_transactions_pending_operation_insert BEFORE INSERT ON transactions "
                    + "WHEN NEW.operation_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM economic_operations "
                    + "WHERE operation_id=NEW.operation_id AND state='PENDING') "
                    + "BEGIN SELECT RAISE(ABORT,'transaction_requires_pending_operation'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_transactions_pending_operation_update BEFORE UPDATE OF operation_id ON transactions "
                    + "WHEN NEW.operation_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM economic_operations "
                    + "WHERE operation_id=NEW.operation_id AND state='PENDING') "
                    + "BEGIN SELECT RAISE(ABORT,'transaction_requires_pending_operation'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_transactions_no_update BEFORE UPDATE ON transactions "
                    + "BEGIN SELECT RAISE(ABORT,'financial_transactions_are_immutable'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_transactions_no_delete BEFORE DELETE ON transactions "
                    + "BEGIN SELECT RAISE(ABORT,'financial_transactions_are_permanent'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_mailbox_receipts_valid_insert BEFORE INSERT ON mailbox_receipts "
                    + "WHEN NEW.operation_id IS NULL OR trim(NEW.operation_id)='' OR length(NEW.operation_id)>128 "
                    + "OR NEW.owner IS NULL OR trim(NEW.owner)='' OR NEW.payload_hash IS NULL "
                    + "OR length(NEW.payload_hash)<>64 OR NEW.payload_hash GLOB '*[^0-9a-f]*' "
                    + "OR NEW.amount<=0 OR NEW.source IS NULL OR length(NEW.source)>128 "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_mailbox_receipt'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_mailbox_receipts_no_update BEFORE UPDATE ON mailbox_receipts "
                    + "BEGIN SELECT RAISE(ABORT,'mailbox_receipts_are_immutable'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_mailbox_receipts_no_delete BEFORE DELETE ON mailbox_receipts "
                    + "BEGIN SELECT RAISE(ABORT,'mailbox_receipts_are_permanent'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_pending_items_delivery_receipt_insert BEFORE INSERT ON pending_items "
                    + "WHEN NEW.delivery_key IS NOT NULL AND NOT EXISTS(SELECT 1 FROM mailbox_receipts r "
                    + "WHERE r.operation_id=NEW.delivery_key AND r.owner=NEW.owner "
                    + "AND r.amount=NEW.amount AND r.source=NEW.source) "
                    + "BEGIN SELECT RAISE(ABORT,'pending_item_requires_matching_receipt'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_pending_items_delivery_key_immutable BEFORE UPDATE OF delivery_key ON pending_items "
                    + "WHEN OLD.delivery_key IS NOT NEW.delivery_key "
                    + "BEGIN SELECT RAISE(ABORT,'pending_item_delivery_key_is_immutable'); END"
        },
        {
            // Existing interest-period rows predate operation receipts. Give them
            // permanent legacy tombstones so reconciliation does not misclassify them.
            "INSERT INTO economic_operations(operation_id,kind,fingerprint,state,result,created,completed_at) "
                    + "SELECT 'legacy-bank-interest:' || account || ':' || period_key,'LEGACY_BANK_INTEREST',"
                    + "printf('%064d',0),'PENDING','',MAX(ts,1),0 FROM bank_interest_runs WHERE operation_id IS NULL",
            "UPDATE economic_operations SET state='COMMITTED',"
                    + "result=(SELECT r.amount FROM bank_interest_runs r WHERE economic_operations.operation_id="
                    + "'legacy-bank-interest:' || r.account || ':' || r.period_key),"
                    + "completed_at=MAX(created,1) WHERE kind='LEGACY_BANK_INTEREST' AND state='PENDING'",
            "UPDATE bank_interest_runs SET operation_id='legacy-bank-interest:' || account || ':' || period_key "
                    + "WHERE operation_id IS NULL"
        },
        {
            // Recreate the validator after operation_id exists, then freeze paid periods.
            "DROP TRIGGER IF EXISTS trg_bank_interest_runs_valid_insert",
            "CREATE TRIGGER trg_bank_interest_runs_valid_insert BEFORE INSERT ON bank_interest_runs "
                    + "WHEN NEW.period_key<0 OR CAST(NEW.amount AS REAL)<=0 OR NEW.operation_id IS NULL OR trim(NEW.operation_id)='' "
                    + "BEGIN SELECT RAISE(ABORT,'invalid_bank_interest_receipt'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bank_interest_runs_no_update BEFORE UPDATE ON bank_interest_runs "
                    + "BEGIN SELECT RAISE(ABORT,'bank_interest_receipts_are_immutable'); END",
            "CREATE TRIGGER IF NOT EXISTS trg_bank_interest_runs_no_delete BEFORE DELETE ON bank_interest_runs "
                    + "BEGIN SELECT RAISE(ABORT,'bank_interest_receipts_are_permanent'); END"
        },
        {
            // Workload-specific indexes: report scans should not walk the economic
            // journal or balances while the single writer is processing player actions.
            "CREATE INDEX IF NOT EXISTS idx_tx_currency_ts_type ON transactions(currency,ts,type)",
            "CREATE INDEX IF NOT EXISTS idx_bal_currency_owner_id ON balances(currency,owner_type,owner_id)",
            "CREATE INDEX IF NOT EXISTS idx_analytics_currency_ts ON analytics(currency,ts DESC)",
            "CREATE INDEX IF NOT EXISTS idx_alerts_ack_id ON alerts(ack,id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_alerts_kind_ts ON alerts(kind,ts)",
            "CREATE INDEX IF NOT EXISTS idx_alerts_ts ON alerts(ts)",
            "CREATE INDEX IF NOT EXISTS idx_stock_trades_ts_company ON stock_trades(ts DESC,company)",
            "CREATE INDEX IF NOT EXISTS idx_bank_accounts_owner_currency ON bank_accounts(owner,currency)",
            "CREATE INDEX IF NOT EXISTS idx_holdings_owner_company ON holdings(owner,company)"
        },
        {
            // Preserve complete item metadata for Bazaar products without changing legacy material products.
            "ALTER TABLE bazaar_products ADD COLUMN item_data TEXT"
        },
        {
            // Durable outbox for external commands awarded by trader offers.
            "CREATE TABLE IF NOT EXISTS trader_command_deliveries(id INTEGER PRIMARY KEY AUTOINCREMENT, operation_id TEXT NOT NULL, ordinal INTEGER NOT NULL, player TEXT NOT NULL, player_name TEXT NOT NULL, command TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'PENDING', attempts INTEGER NOT NULL DEFAULT 0, next_attempt INTEGER NOT NULL DEFAULT 0, last_error TEXT NOT NULL DEFAULT '', delivered_at INTEGER NOT NULL DEFAULT 0, UNIQUE(operation_id,ordinal))",
            "CREATE INDEX IF NOT EXISTS idx_trader_command_pending ON trader_command_deliveries(state,next_attempt,id)"
        },
        {
            // Durable, database-backed coordination primitives. Redis is deliberately
            // not authoritative; these rows remain recoverable from the SQL database.
            "CREATE TABLE IF NOT EXISTS cluster_outbox(event_id TEXT PRIMARY KEY, event_type TEXT NOT NULL, payload TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'PENDING', created_at INTEGER NOT NULL, available_at INTEGER NOT NULL DEFAULT 0, attempts INTEGER NOT NULL DEFAULT 0, lease_owner TEXT NOT NULL DEFAULT '', lease_until INTEGER NOT NULL DEFAULT 0, delivered_at INTEGER NOT NULL DEFAULT 0, last_error TEXT NOT NULL DEFAULT '')",
            "CREATE INDEX IF NOT EXISTS idx_cluster_outbox_dispatch ON cluster_outbox(state,available_at,lease_until,created_at)",
            "CREATE TABLE IF NOT EXISTS cluster_outbox_deliveries(event_id TEXT NOT NULL, consumer_id TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'PENDING', attempts INTEGER NOT NULL DEFAULT 0, available_at INTEGER NOT NULL DEFAULT 0, lease_owner TEXT NOT NULL DEFAULT '', lease_until INTEGER NOT NULL DEFAULT 0, delivered_at INTEGER NOT NULL DEFAULT 0, last_error TEXT NOT NULL DEFAULT '', PRIMARY KEY(event_id,consumer_id), FOREIGN KEY(event_id) REFERENCES cluster_outbox(event_id))",
            "CREATE INDEX IF NOT EXISTS idx_cluster_delivery_dispatch ON cluster_outbox_deliveries(consumer_id,state,available_at,lease_until,event_id)",
            "CREATE TABLE IF NOT EXISTS cluster_consumer_receipts(event_id TEXT NOT NULL, consumer_id TEXT NOT NULL, processed_at INTEGER NOT NULL, PRIMARY KEY(event_id,consumer_id), FOREIGN KEY(event_id) REFERENCES cluster_outbox(event_id))",
            "CREATE TABLE IF NOT EXISTS cluster_locks(lock_name TEXT PRIMARY KEY, owner_id TEXT NOT NULL, fencing_token INTEGER NOT NULL, expires_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS cluster_fences(resource_key TEXT PRIMARY KEY, last_token INTEGER NOT NULL, owner_id TEXT NOT NULL, updated_at INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS cluster_nodes(server_id TEXT PRIMARY KEY, started_at INTEGER NOT NULL, heartbeat_at INTEGER NOT NULL, state TEXT NOT NULL, metadata TEXT NOT NULL DEFAULT '')",
            "CREATE INDEX IF NOT EXISTS idx_cluster_nodes_heartbeat ON cluster_nodes(state,heartbeat_at)"
        },
        {
            // Stable per-account mutex rows serialize read/modify/write balance operations
            // across independent server processes using a shared SQL database.
            "CREATE TABLE IF NOT EXISTS balance_locks(owner_type TEXT NOT NULL, owner_id TEXT NOT NULL, currency TEXT NOT NULL, PRIMARY KEY(owner_type,owner_id,currency))"
        },
        {
            // Distributed leases prevent multiple servers from executing the same external company service command concurrently.
            "ALTER TABLE company_service_deliveries ADD COLUMN lease_owner TEXT NOT NULL DEFAULT '' CHECK(length(lease_owner)<=128)",
            "ALTER TABLE company_service_deliveries ADD COLUMN lease_until INTEGER NOT NULL DEFAULT 0 CHECK(lease_until>=0)",
            "CREATE INDEX IF NOT EXISTS idx_company_service_delivery_lease ON company_service_deliveries(state,next_attempt,lease_until,id)"
        },
        {
            // Trader command rewards are external side effects and need the same cross-node claim discipline.
            "ALTER TABLE trader_command_deliveries ADD COLUMN lease_owner TEXT NOT NULL DEFAULT '' CHECK(length(lease_owner)<=128)",
            "ALTER TABLE trader_command_deliveries ADD COLUMN lease_until INTEGER NOT NULL DEFAULT 0 CHECK(lease_until>=0)",
            "CREATE INDEX IF NOT EXISTS idx_trader_command_delivery_lease ON trader_command_deliveries(state,next_attempt,lease_until,id)"
        },
        {
            // Route player-bound command deliveries to the node where the player is online.
            "CREATE TABLE IF NOT EXISTS cluster_player_presence(player_uuid TEXT PRIMARY KEY,server_id TEXT NOT NULL,heartbeat_at INTEGER NOT NULL CHECK(heartbeat_at>=0))",
            "CREATE INDEX IF NOT EXISTS idx_cluster_player_presence_server_heartbeat ON cluster_player_presence(server_id,heartbeat_at)"
        },
        {
            // Keep delivered-event retention bounded without scanning the entire outbox.
            "CREATE INDEX IF NOT EXISTS idx_cluster_outbox_retention ON cluster_outbox(state,delivered_at,event_id)"
        },
        {
            // Bind each logical server-id to one live process instance.
            "ALTER TABLE cluster_nodes ADD COLUMN instance_id TEXT NOT NULL DEFAULT ''"
        },
        {
            // Bazaar book/summary lookups sort trades by the monotonic trade id, not timestamp.
            // The previous (product,ts) index forced an extra sort for latest-trade reads.
            "CREATE INDEX IF NOT EXISTS idx_bzt_product_id ON bazaar_trades(product,id)"
        }
    };

    static Map<String, String> expectedTriggerTables() throws SQLException {
        return PostgreSqlMigrationDialect.collectTriggerTables(STEPS);
    }

    static Map<String, PostgreSqlMigrationDialect.TriggerDefinition> expectedTriggerDefinitions() throws SQLException {
        return PostgreSqlMigrationDialect.collectTriggerDefinitions(STEPS);
    }

    static Map<String, String> expectedTriggerFunctionBodies() throws SQLException {
        return PostgreSqlMigrationDialect.collectTriggerFunctionBodies(STEPS);
    }

    static Map<String, String> expectedMySqlTriggerStatements() throws SQLException {
        return MySqlMigrationDialect.collectTriggerStatements(STEPS);
    }

    static Map<String, MySqlMigrationDialect.IndexDefinition> expectedMySqlIndexDefinitions()
            throws SQLException {
        Map<String, MySqlMigrationDialect.IndexDefinition> indexes = new java.util.LinkedHashMap<>();
        for (String[] step : STEPS) {
            for (String sql : step) {
                if (!sql.stripLeading().regionMatches(true, 0, "CREATE", 0, 6)) continue;
                if (!sql.matches("(?is)^\\s*CREATE\\s+(?:UNIQUE\\s+)?INDEX\\b[\\s\\S]*$")) continue;
                MySqlMigrationDialect.IndexDefinition definition =
                        MySqlMigrationDialect.parseIndexDefinition(sql);
                MySqlMigrationDialect.IndexDefinition previous = indexes.putIfAbsent(
                        definition.name().toLowerCase(java.util.Locale.ROOT), definition);
                if (previous != null && !previous.equals(definition)) {
                    throw new SQLException("MySQL/MariaDB index name is reused with a different definition: "
                            + definition.name());
                }
            }
        }
        return Map.copyOf(indexes);
    }

    record KeyConstraint(String table, String kind, List<String> columns) {}

    /** Primary and table/column UNIQUE constraints required by the migration DDL. */
    static List<KeyConstraint> expectedKeyConstraints() {
        java.util.Set<KeyConstraint> constraints = new java.util.LinkedHashSet<>();
        constraints.add(new KeyConstraint("meta", "p", List.of("key")));
        java.util.regex.Pattern create = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\((.*)\\)\\s*$");
        java.util.regex.Pattern tableKey = java.util.regex.Pattern.compile(
                "(?is)^(?:CONSTRAINT\\s+[A-Za-z_][A-Za-z0-9_]*\\s+)?(PRIMARY\\s+KEY|UNIQUE)\\s*\\(([^)]*)\\)\\s*$");
        java.util.regex.Pattern column = java.util.regex.Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)\\s+");
        java.util.regex.Pattern keyColumn = java.util.regex.Pattern.compile(
                "(?i)^\\s*([A-Za-z_][A-Za-z0-9_]*)(?:\\s+(?:ASC|DESC))?\\s*$");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher table = create.matcher(sql);
                if (!table.matches()) continue;
                String tableName = table.group(1).toLowerCase(java.util.Locale.ROOT);
                for (String definition : splitColumnDefinitions(table.group(2))) {
                    String trimmed = definition.trim();
                    java.util.regex.Matcher tableConstraint = tableKey.matcher(trimmed);
                    if (tableConstraint.matches()) {
                        String kind = tableConstraint.group(1).toUpperCase(java.util.Locale.ROOT).startsWith("PRIMARY") ? "p" : "u";
                        List<String> names = new java.util.ArrayList<>();
                        for (String item : splitColumnDefinitions(tableConstraint.group(2))) {
                            java.util.regex.Matcher parsed = keyColumn.matcher(item);
                            if (!parsed.matches()) throw new IllegalStateException("Unsupported key column in migration: " + definition);
                            names.add(parsed.group(1).toLowerCase(java.util.Locale.ROOT));
                        }
                        constraints.add(new KeyConstraint(tableName, kind, List.copyOf(names)));
                        continue;
                    }
                    java.util.regex.Matcher name = column.matcher(trimmed);
                    if (!name.find()) continue;
                    String columnName = name.group(1).toLowerCase(java.util.Locale.ROOT);
                    if (java.util.regex.Pattern.compile("(?i)\\bPRIMARY\\s+KEY\\b").matcher(trimmed).find()) {
                        constraints.add(new KeyConstraint(tableName, "p", List.of(columnName)));
                    } else if (java.util.regex.Pattern.compile("(?i)\\bUNIQUE\\b").matcher(trimmed).find()) {
                        constraints.add(new KeyConstraint(tableName, "u", List.of(columnName)));
                    }
                }
            }
        }
        return List.copyOf(constraints);
    }

    record ForeignKey(String table, String column, String referencedTable, String referencedColumn, String deleteAction, String updateAction) {}

    private static String foreignKeyAction(String definition, String operation) {
        java.util.regex.Matcher action = java.util.regex.Pattern.compile(
                "(?i)\\bON\\s+" + operation + "\\s+(NO\\s+ACTION|RESTRICT|CASCADE|SET\\s+NULL|SET\\s+DEFAULT)\\b")
                .matcher(definition);
        if (!action.find()) {
            if (java.util.regex.Pattern.compile("(?i)\\bON\\s+" + operation + "\\b").matcher(definition).find()) {
                throw new IllegalStateException("Unsupported foreign key action in migration: " + definition);
            }
            return "a";
        }
        return switch (action.group(1).replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT)) {
            case "NO ACTION" -> "a";
            case "RESTRICT" -> "r";
            case "CASCADE" -> "c";
            case "SET NULL" -> "n";
            case "SET DEFAULT" -> "d";
            default -> throw new IllegalStateException("Unsupported foreign key action: " + action.group(1));
        };
    }

    static List<ForeignKey> expectedForeignKeys() {
        java.util.Set<ForeignKey> keys = new java.util.LinkedHashSet<>();
        java.util.regex.Pattern create = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\((.*)\\)\\s*$");
        java.util.regex.Pattern alter = java.util.regex.Pattern.compile(
                "(?i)^\\s*ALTER\\s+TABLE\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+ADD\\s+COLUMN\\s+([A-Za-z_][A-Za-z0-9_]*)\\b(.*)$");
        java.util.regex.Pattern inlineReference = java.util.regex.Pattern.compile(
                "(?i)\\bREFERENCES\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)");
        java.util.regex.Pattern tableReference = java.util.regex.Pattern.compile(
                "(?i)^\\s*(?:CONSTRAINT\\s+[A-Za-z_][A-Za-z0-9_]*\\s+)?FOREIGN\\s+KEY\\s*"
                        + "\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)\\s*REFERENCES\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher createMatch = create.matcher(sql);
                if (createMatch.matches()) {
                    String table = createMatch.group(1).toLowerCase(java.util.Locale.ROOT);
                    for (String definition : splitColumnDefinitions(createMatch.group(2))) {
                        String trimmed = definition.trim();
                        java.util.regex.Matcher tableMatch = tableReference.matcher(trimmed);
                        if (trimmed.matches("(?is)^(?:CONSTRAINT\\s+[A-Za-z_][A-Za-z0-9_]*\\s+)?FOREIGN\\s+KEY\\b[\\s\\S]*")) {
                            if (!tableMatch.find()) {
                                throw new IllegalStateException("Unsupported table-level foreign key definition: " + trimmed);
                            }
                            keys.add(new ForeignKey(table, tableMatch.group(1).toLowerCase(java.util.Locale.ROOT),
                                    tableMatch.group(2).toLowerCase(java.util.Locale.ROOT),
                                    tableMatch.group(3).toLowerCase(java.util.Locale.ROOT),
                                    foreignKeyAction(trimmed.substring(tableMatch.end()), "DELETE"),
                                    foreignKeyAction(trimmed.substring(tableMatch.end()), "UPDATE")));
                            continue;
                        }
                        java.util.regex.Matcher column = java.util.regex.Pattern
                                .compile("^([A-Za-z_][A-Za-z0-9_]*)\\s+").matcher(trimmed);
                        if (!column.find()) {
                            if (inlineReference.matcher(trimmed).find()) {
                                throw new IllegalStateException("Could not identify foreign-key column: " + trimmed);
                            }
                            continue;
                        }
                        java.util.regex.Matcher reference = inlineReference.matcher(trimmed);
                        if (reference.find()) {
                            keys.add(new ForeignKey(table, column.group(1).toLowerCase(java.util.Locale.ROOT),
                                    reference.group(1).toLowerCase(java.util.Locale.ROOT),
                                    reference.group(2).toLowerCase(java.util.Locale.ROOT),
                                    foreignKeyAction(trimmed.substring(reference.end()), "DELETE"),
                                    foreignKeyAction(trimmed.substring(reference.end()), "UPDATE")));
                        }
                    }
                    continue;
                }
                java.util.regex.Matcher alterMatch = alter.matcher(sql);
                if (alterMatch.matches()) {
                    java.util.regex.Matcher reference = inlineReference.matcher(alterMatch.group(3));
                    if (reference.find()) {
                        keys.add(new ForeignKey(alterMatch.group(1).toLowerCase(java.util.Locale.ROOT),
                                alterMatch.group(2).toLowerCase(java.util.Locale.ROOT),
                                reference.group(1).toLowerCase(java.util.Locale.ROOT),
                                reference.group(2).toLowerCase(java.util.Locale.ROOT),
                                foreignKeyAction(alterMatch.group(3).substring(reference.end()), "DELETE"),
                                foreignKeyAction(alterMatch.group(3).substring(reference.end()), "UPDATE")));
                    }
                }
            }
        }
        return List.copyOf(keys);
    }

    static List<String> expectedTableNames() {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        names.add("meta");
        java.util.regex.Pattern table = java.util.regex.Pattern.compile(
                "(?i)^\\s*CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher match = table.matcher(sql);
                if (match.find()) names.add(match.group(1));
            }
        }
        return List.copyOf(names);
    }

    static Map<String, String> expectedIndexTables() {
        Map<String, String> indexes = new java.util.LinkedHashMap<>();
        java.util.regex.Pattern index = java.util.regex.Pattern.compile(
                "(?i)^\\s*CREATE\\s+(?:UNIQUE\\s+)?INDEX(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)\\s+ON\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher match = index.matcher(sql);
                if (match.find()) {
                    String name = match.group(1).toLowerCase(java.util.Locale.ROOT);
                    String table = match.group(2).toLowerCase(java.util.Locale.ROOT);
                    String previous = indexes.putIfAbsent(name, table);
                    if (previous != null && !previous.equals(table)) {
                        throw new IllegalStateException("Index name is reused on different tables: " + name);
                    }
                }
            }
        }
        return Map.copyOf(indexes);
    }

    /** Partial-index predicates that must remain identical on remote engines. */
    /** PostgreSQL column types expected after the explicit SQLite-to-PostgreSQL type mapping. */
    record PostgreSqlColumnDefinition(String type, boolean notNull, String defaultExpression, boolean identity) {}

    /** Full PostgreSQL column contract derived from every table and ALTER migration. */
    static Map<String, Map<String, PostgreSqlColumnDefinition>> expectedPostgreSqlColumnDefinitions() {
        Map<String, Map<String, PostgreSqlColumnDefinition>> columns = new java.util.LinkedHashMap<>();
        putExpectedColumnDefinition(columns, "meta", "key",
                new PostgreSqlColumnDefinition("text", true, null, false));
        putExpectedColumnDefinition(columns, "meta", "value",
                new PostgreSqlColumnDefinition("text", false, null, false));
        java.util.regex.Pattern create = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\((.*)\\)\\s*$");
        java.util.regex.Pattern alter = java.util.regex.Pattern.compile(
                "(?is)^\\s*ALTER\\s+TABLE\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+ADD\\s+COLUMN\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b(.*)$");
        java.util.regex.Pattern column = java.util.regex.Pattern.compile(
                "^([A-Za-z_][A-Za-z0-9_]*)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
        java.util.regex.Pattern notNull = java.util.regex.Pattern.compile("(?i)\\bNOT\\s+NULL\\b");
        java.util.regex.Pattern primaryKey = java.util.regex.Pattern.compile("(?i)\\bPRIMARY\\s+KEY\\b");
        java.util.regex.Pattern identity = java.util.regex.Pattern.compile("(?i)\\bAUTOINCREMENT\\b");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher table = create.matcher(sql);
                if (table.matches()) {
                    String tableName = table.group(1).toLowerCase(java.util.Locale.ROOT);
                    for (String definition : splitColumnDefinitions(table.group(2))) {
                        String trimmed = definition.trim();
                        if (trimmed.matches("(?is)^(?:PRIMARY|UNIQUE|FOREIGN|CHECK|CONSTRAINT)\\b[\\s\\S]*")) continue;
                        java.util.regex.Matcher parsed = column.matcher(trimmed);
                        if (!parsed.find()) continue;
                        String name = parsed.group(1).toLowerCase(java.util.Locale.ROOT);
                        String type = postgreSqlType(parsed.group(2), sql);
                        boolean required = notNull.matcher(trimmed).find() || primaryKey.matcher(trimmed).find();
                        boolean generated = identity.matcher(trimmed).find();
                        String defaultValue = extractDefaultExpression(trimmed, sql);
                        putExpectedColumnDefinition(columns, tableName, name,
                                new PostgreSqlColumnDefinition(type, required, defaultValue, generated));
                    }
                    continue;
                }
                java.util.regex.Matcher added = alter.matcher(sql);
                if (added.matches()) {
                    String tableName = added.group(1).toLowerCase(java.util.Locale.ROOT);
                    String name = added.group(2).toLowerCase(java.util.Locale.ROOT);
                    String type = postgreSqlType(added.group(3), sql);
                    String options = added.group(4);
                    boolean required = notNull.matcher(options).find() || primaryKey.matcher(options).find();
                    boolean generated = identity.matcher(options).find();
                    String defaultValue = extractDefaultExpression(options, sql);
                    putExpectedColumnDefinition(columns, tableName, name,
                            new PostgreSqlColumnDefinition(type, required, defaultValue, generated));
                }
            }
        }
        for (KeyConstraint key : expectedKeyConstraints()) {
            if (!"p".equals(key.kind())) continue;
            for (String name : key.columns()) {
                Map<String, PostgreSqlColumnDefinition> table = columns.get(key.table());
                PostgreSqlColumnDefinition current = table == null ? null : table.get(name);
                if (current == null) throw new IllegalStateException("Primary key column is missing from migration definitions: "
                        + key.table() + "." + name);
                table.put(name, new PostgreSqlColumnDefinition(current.type(), true,
                        current.defaultExpression(), current.identity()));
            }
        }
        for (Map.Entry<String, List<String>> expected : expectedColumns().entrySet()) {
            Map<String, PostgreSqlColumnDefinition> actual = columns.get(expected.getKey());
            for (String name : expected.getValue()) {
                if (actual == null || !actual.containsKey(name)) {
                    throw new IllegalStateException("Could not derive PostgreSQL column definition for migrated column "
                            + expected.getKey() + "." + name);
                }
            }
        }
        Map<String, Map<String, PostgreSqlColumnDefinition>> result = new java.util.LinkedHashMap<>();
        columns.forEach((table, definitions) -> result.put(table,
                java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(definitions))));
        return java.util.Collections.unmodifiableMap(result);
    }

    static Map<String, Map<String, String>> expectedPostgreSqlColumnTypes() {
        Map<String, Map<String, String>> types = new java.util.LinkedHashMap<>();
        expectedPostgreSqlColumnDefinitions().forEach((table, definitions) -> {
            Map<String, String> tableTypes = new java.util.LinkedHashMap<>();
            definitions.forEach((column, definition) -> tableTypes.put(column, definition.type()));
            types.put(table, Map.copyOf(tableTypes));
        });
        return Map.copyOf(types);
    }

    private static String extractDefaultExpression(String definition, String sql) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "(?is)\\bDEFAULT\\s+('(?:''|[^'])*'|-?\\d+(?:\\.\\d+)?|NULL)(?=\\s|,|\\)|$)")
                .matcher(definition);
        if (!matcher.find()) {
            if (java.util.regex.Pattern.compile("(?i)\\bDEFAULT\\b").matcher(definition).find()) {
                throw new IllegalStateException("Unsupported PostgreSQL default expression in migration: " + sql);
            }
            return null;
        }
        String value = matcher.group(1).trim();
        if (matcher.find()) throw new IllegalStateException("Multiple defaults in migration column definition: " + sql);
        return value;
    }

    private static void putExpectedColumnDefinition(
            Map<String, Map<String, PostgreSqlColumnDefinition>> columns,
            String table, String column, PostgreSqlColumnDefinition definition) {
        Map<String, PostgreSqlColumnDefinition> tableColumns =
                columns.computeIfAbsent(table, ignored -> new java.util.LinkedHashMap<>());
        PostgreSqlColumnDefinition previous = tableColumns.get(column);
        if (previous == null) {
            tableColumns.put(column, definition);
            return;
        }
        if (!previous.type().equals(definition.type())
                || (previous.defaultExpression() != null && definition.defaultExpression() != null
                    && !previous.defaultExpression().equals(definition.defaultExpression()))
                || (previous.identity() && !definition.identity())
                || (definition.identity() && !previous.identity())) {
            throw new IllegalStateException("Column definition changes across migrations: " + table + "." + column);
        }
        String defaultValue = previous.defaultExpression() == null
                ? definition.defaultExpression() : previous.defaultExpression();
        tableColumns.put(column, new PostgreSqlColumnDefinition(previous.type(),
                previous.notNull() || definition.notNull(), defaultValue,
                previous.identity() || definition.identity()));
    }

    private static String postgreSqlType(String sourceType, String sql) {
        return switch (sourceType.toUpperCase(java.util.Locale.ROOT)) {
            case "TEXT" -> "text";
            case "INTEGER" -> "bigint";
            case "REAL" -> "double precision";
            default -> throw new IllegalStateException("Unsupported PostgreSQL column type in migration: " + sql);
        };
    }

    private static void putExpectedColumnType(Map<String, Map<String, String>> columns,
                                              String table, String column, String type) {
        String previous = columns.computeIfAbsent(table, ignored -> new java.util.LinkedHashMap<>())
                .putIfAbsent(column, type);
        if (previous != null && !previous.equals(type)) {
            throw new IllegalStateException("Column type changes across migrations: " + table + "." + column);
        }
    }

    record CheckConstraint(String table, String name, List<String> columns, String expression) {}

    /** Required inline CHECK constraints, their PostgreSQL expressions and names. */
    static List<CheckConstraint> expectedCheckConstraints() {
        java.util.Set<CheckConstraint> constraints = new java.util.LinkedHashSet<>();
        java.util.Map<String, Integer> generatedNames = new java.util.HashMap<>();
        java.util.regex.Pattern create = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\((.*)\\)\\s*$");
        java.util.regex.Pattern alter = java.util.regex.Pattern.compile(
                "(?is)^\\s*ALTER\\s+TABLE\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+ADD\\s+COLUMN\\s+([A-Za-z_][A-Za-z0-9_]*)\\b(.*)$");
        java.util.regex.Pattern check = java.util.regex.Pattern.compile("(?is)\\bCHECK\\s*\\(");
        java.util.regex.Pattern column = java.util.regex.Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)\\s+");
        java.util.regex.Pattern explicitName = java.util.regex.Pattern.compile("(?i)\\bCONSTRAINT\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher table = create.matcher(sql);
                if (table.matches()) {
                    String tableName = table.group(1).toLowerCase(java.util.Locale.ROOT);
                    for (String definition : splitColumnDefinitions(table.group(2))) {
                        java.util.regex.Matcher checkMatch = check.matcher(definition);
                        if (!checkMatch.find()) continue;
                        String trimmed = definition.trim();
                        if (trimmed.matches("(?is)^(?:CONSTRAINT\\s+\\w+\\s+)?CHECK\\b[\\s\\S]*")) {
                            throw new IllegalStateException("Table-level CHECK constraints require explicit PostgreSQL mapping: " + definition);
                        }
                        java.util.regex.Matcher columnName = column.matcher(trimmed);
                        if (!columnName.find()) {
                            throw new IllegalStateException("Could not identify CHECK constraint column: " + definition);
                        }
                        String columnValue = columnName.group(1).toLowerCase(java.util.Locale.ROOT);
                        String expression = extractCheckExpression(definition, checkMatch.start());
                        if (checkMatch.find()) throw new IllegalStateException("Multiple CHECK constraints in one column definition require explicit naming: " + definition);
                        java.util.regex.Matcher named = explicitName.matcher(trimmed);
                        String name;
                        if (named.find()) name = named.group(1).toLowerCase(java.util.Locale.ROOT);
                        else {
                            String key = tableName + "." + columnValue;
                            int suffix = generatedNames.merge(key, 1, Integer::sum) - 1;
                            name = tableName + "_" + columnValue + "_check" + (suffix == 0 ? "" : suffix);
                        }
                        constraints.add(new CheckConstraint(tableName, name, List.of(columnValue), expression));
                    }
                    continue;
                }
                java.util.regex.Matcher added = alter.matcher(sql);
                if (added.matches()) {
                    java.util.regex.Matcher checkMatch = check.matcher(added.group(3));
                    if (!checkMatch.find()) continue;
                    String tableName = added.group(1).toLowerCase(java.util.Locale.ROOT);
                    String columnValue = added.group(2).toLowerCase(java.util.Locale.ROOT);
                    String expression = extractCheckExpression(added.group(3), checkMatch.start());
                    if (checkMatch.find()) throw new IllegalStateException("Multiple CHECK constraints in one added column require explicit naming: " + sql);
                    java.util.regex.Matcher named = explicitName.matcher(added.group(3));
                    String name;
                    if (named.find()) name = named.group(1).toLowerCase(java.util.Locale.ROOT);
                    else {
                        String key = tableName + "." + columnValue;
                        int suffix = generatedNames.merge(key, 1, Integer::sum) - 1;
                        name = tableName + "_" + columnValue + "_check" + (suffix == 0 ? "" : suffix);
                    }
                    constraints.add(new CheckConstraint(tableName, name, List.of(columnValue), expression));
                }
            }
        }
        return List.copyOf(constraints);
    }

    private static String extractCheckExpression(String source, int checkStart) {
        int open = source.indexOf('(', checkStart);
        if (open < 0) throw new IllegalStateException("CHECK constraint has no opening parenthesis: " + source);
        int depth = 0;
        boolean singleQuoted = false;
        boolean doubleQuoted = false;
        for (int i = open; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (singleQuoted) {
                if (ch == '\'' && i + 1 < source.length() && source.charAt(i + 1) == '\'') { i++; continue; }
                if (ch == '\'') singleQuoted = false;
                continue;
            }
            if (doubleQuoted) {
                if (ch == '"' && i + 1 < source.length() && source.charAt(i + 1) == '"') { i++; continue; }
                if (ch == '"') doubleQuoted = false;
                continue;
            }
            if (ch == '\'') singleQuoted = true;
            else if (ch == '"') doubleQuoted = true;
            else if (ch == '(') depth++;
            else if (ch == ')' && --depth == 0) return source.substring(open + 1, i).trim();
        }
        throw new IllegalStateException("Unbalanced CHECK constraint expression: " + source);
    }

    static Map<String, String> expectedIndexPredicates() {
        Map<String, String> predicates = new java.util.LinkedHashMap<>();
        java.util.regex.Pattern index = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+(?:UNIQUE\\s+)?INDEX(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)\\s+ON\\s+[A-Za-z_][A-Za-z0-9_]*\\s*\\([^)]*\\)([\\s\\S]*)$");
        java.util.regex.Pattern where = java.util.regex.Pattern.compile("(?is)\\bWHERE\\b([\\s\\S]*)$");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher match = index.matcher(sql);
                if (!match.matches()) continue;
                java.util.regex.Matcher predicate = where.matcher(match.group(2));
                if (!predicate.find()) continue;
                String name = match.group(1).toLowerCase(java.util.Locale.ROOT);
                String value = predicate.group(1).replaceAll("\\s+", " ").trim();
                String previous = predicates.putIfAbsent(name, value);
                if (previous != null && !previous.equals(value)) throw new IllegalStateException("Partial index name is reused with different predicates: " + name);
            }
        }
        return Map.copyOf(predicates);
    }
    /** Ordered key columns for fail-closed remote index verification. */
    static Map<String, List<String>> expectedIndexColumns() {
        Map<String, List<String>> indexes = new java.util.LinkedHashMap<>();
        java.util.regex.Pattern index = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+(?:UNIQUE\\s+)?INDEX(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)\\s+ON\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([^)]*)\\)");
        java.util.regex.Pattern column = java.util.regex.Pattern.compile(
                "(?i)^\\s*([A-Za-z_][A-Za-z0-9_]*)(?:\\s+COLLATE\\s+[A-Za-z_][A-Za-z0-9_]*)?(?:\\s+(?:ASC|DESC))?\\s*$");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher match = index.matcher(sql);
                if (!match.find()) continue;
                List<String> names = new java.util.ArrayList<>();
                for (String definition : splitColumnDefinitions(match.group(3))) {
                    java.util.regex.Matcher parsed = column.matcher(definition);
                    if (!parsed.matches()) throw new IllegalStateException("Unsupported index column expression in migration: " + sql);
                    names.add(parsed.group(1).toLowerCase(java.util.Locale.ROOT));
                }
                String name = match.group(1).toLowerCase(java.util.Locale.ROOT);
                List<String> immutable = List.copyOf(names);
                List<String> previous = indexes.putIfAbsent(name, immutable);
                if (previous != null && !previous.equals(immutable)) throw new IllegalStateException("Index name is reused with different columns: " + name);
            }
        }
        return Map.copyOf(indexes);
    }
    /** PostgreSQL index keys, including translated expressions and explicit sort direction. */
    static Map<String, List<String>> expectedPostgreSqlIndexColumns() {
        Map<String, List<String>> indexes = new java.util.LinkedHashMap<>();
        java.util.regex.Pattern index = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+(?:UNIQUE\\s+)?INDEX(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)\\s+ON\\s+[A-Za-z_][A-Za-z0-9_]*\\s*\\(([^)]*)\\)");
        java.util.regex.Pattern noCase = java.util.regex.Pattern.compile(
                "(?i)^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s+COLLATE\\s+NOCASE(?:\\s+(ASC|DESC))?\\s*$");
        java.util.regex.Pattern column = java.util.regex.Pattern.compile(
                "(?i)^\\s*([A-Za-z_][A-Za-z0-9_]*)(?:\\s+COLLATE\\s+[A-Za-z_][A-Za-z0-9_]*)?(?:\\s+(ASC|DESC))?\\s*$");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher match = index.matcher(sql);
                if (!match.find()) continue;
                List<String> expressions = new java.util.ArrayList<>();
                for (String definition : splitColumnDefinitions(match.group(2))) {
                    java.util.regex.Matcher expression = noCase.matcher(definition);
                    if (expression.matches()) {
                        String translated = "lower(" + expression.group(1).toLowerCase(java.util.Locale.ROOT)
                                + " collate \"C\")";
                        if ("DESC".equalsIgnoreCase(expression.group(2))) translated += " desc";
                        expressions.add(translated);
                        continue;
                    }
                    java.util.regex.Matcher parsed = column.matcher(definition);
                    if (!parsed.matches()) {
                        throw new IllegalStateException("Unsupported PostgreSQL index expression in migration: " + sql);
                    }
                    String name = parsed.group(1).toLowerCase(java.util.Locale.ROOT);
                    expressions.add("DESC".equalsIgnoreCase(parsed.group(2)) ? name + " desc" : name);
                }
                indexes.put(match.group(1).toLowerCase(java.util.Locale.ROOT), List.copyOf(expressions));
            }
        }
        return Map.copyOf(indexes);
    }

    static Map<String, String> expectedUniqueIndexTables() {
        Map<String, String> indexes = new java.util.LinkedHashMap<>();
        java.util.regex.Pattern index = java.util.regex.Pattern.compile(
                "(?i)^\\s*CREATE\\s+UNIQUE\\s+INDEX(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)\\s+ON\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher match = index.matcher(sql);
                if (match.find()) {
                    String name = match.group(1).toLowerCase(java.util.Locale.ROOT);
                    String table = match.group(2).toLowerCase(java.util.Locale.ROOT);
                    String previous = indexes.putIfAbsent(name, table);
                    if (previous != null && !previous.equals(table)) {
                        throw new IllegalStateException("Unique index name is reused on different tables: " + name);
                    }
                }
            }
        }
        return Map.copyOf(indexes);
    }

    static Map<String, List<String>> expectedColumns() {
        Map<String, java.util.Set<String>> columns = new java.util.LinkedHashMap<>();
        java.util.Set<String> createdTables = new java.util.HashSet<>();
        columns.put("meta", new java.util.LinkedHashSet<>(List.of("key", "value")));
        java.util.regex.Pattern create = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+TABLE(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\((.*)\\)\\s*$");
        java.util.regex.Pattern alter = java.util.regex.Pattern.compile(
                "(?i)^\\s*ALTER\\s+TABLE\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+ADD\\s+COLUMN\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
        for (String[] step : STEPS) {
            for (String sql : step) {
                java.util.regex.Matcher createMatch = create.matcher(sql);
                if (createMatch.matches()) {
                    String table = createMatch.group(1).toLowerCase(java.util.Locale.ROOT);
                    createdTables.add(table);
                    java.util.Set<String> names = columns.computeIfAbsent(table, ignored -> new java.util.LinkedHashSet<>());
                    for (String definition : splitColumnDefinitions(createMatch.group(2))) {
                        String trimmed = definition.trim();
                        java.util.regex.Matcher column = java.util.regex.Pattern
                                .compile("^([A-Za-z_][A-Za-z0-9_]*)\\s+").matcher(trimmed);
                        if (!column.find()) continue;
                        String name = column.group(1).toLowerCase(java.util.Locale.ROOT);
                        if (!java.util.Set.of("primary", "unique", "foreign", "check", "constraint").contains(name)) {
                            names.add(name);
                        }
                    }
                    continue;
                }
                java.util.regex.Matcher alterMatch = alter.matcher(sql);
                if (alterMatch.find()) {
                    String table = alterMatch.group(1).toLowerCase(java.util.Locale.ROOT);
                    String column = alterMatch.group(2).toLowerCase(java.util.Locale.ROOT);
                    columns.computeIfAbsent(table, ignored -> new java.util.LinkedHashSet<>()).add(column);
                }
            }
        }
        for (String table : expectedTableNames()) {
            String normalized = table.toLowerCase(java.util.Locale.ROOT);
            if ((!"meta".equals(normalized) && !createdTables.contains(normalized))
                    || !columns.containsKey(normalized) || columns.get(normalized).isEmpty()) {
                throw new IllegalStateException("Migration column inventory could not parse table '" + table + "'.");
            }
        }
        Map<String, List<String>> result = new java.util.LinkedHashMap<>();
        columns.forEach((table, names) -> result.put(table, List.copyOf(names)));
        return Map.copyOf(result);
    }

    private static List<String> splitColumnDefinitions(String body) {
        List<String> definitions = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            if (ch == '\'') {
                if (quoted && i + 1 < body.length() && body.charAt(i + 1) == '\'') {
                    current.append(ch).append(body.charAt(++i));
                    continue;
                }
                quoted = !quoted;
            } else if (!quoted) {
                if (ch == '(') {
                    depth++;
                } else if (ch == ')') {
                    if (depth == 0) {
                        throw new IllegalStateException("Unbalanced closing parenthesis in migration table definition.");
                    }
                    depth--;
                } else if (ch == ',' && depth == 0) {
                    definitions.add(current.toString());
                    current.setLength(0);
                    continue;
                }
            }
            current.append(ch);
        }
        if (quoted || depth != 0) {
            throw new IllegalStateException("Unterminated quote or unbalanced parentheses in migration table definition.");
        }
        if (current.length() > 0) definitions.add(current.toString());
        return definitions;
    }

    /**
     * Immutable per-version MySQL/MariaDB execution plan. Statement keys are
     * positional and stable; every statement must have an explicit translator
     * and recovery policy before a future runner may execute the plan.
     */
    static List<MySqlMigrationJournal.PlannedStatement> mySqlMigrationPlan(int version)
            throws SQLException {
        if (version < 1 || version > STEPS.length) {
            throw new SQLException("Unsupported MySQL/MariaDB migration version: " + version);
        }
        String[] source = STEPS[version - 1];
        List<MySqlMigrationJournal.PlannedStatement> plan = new java.util.ArrayList<>(source.length);
        for (int ordinal = 0; ordinal < source.length; ordinal++) {
            String sql = source[ordinal];
            MySqlMigrationJournal.RecoveryPolicy policy =
                    MySqlMigrationDialect.recoveryPolicyForStatement(sql);
            plan.add(new MySqlMigrationJournal.PlannedStatement(
                    "v" + version + ":s" + ordinal, sql, policy));
        }
        return List.copyOf(plan);
    }

    static String previousMySqlTriggerDefinition(int version, int ordinal, String triggerName)
            throws SQLException {
        if (version < 1 || version > STEPS.length || ordinal < 0 || ordinal >= STEPS[version - 1].length
                || triggerName == null || !triggerName.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new SQLException("Invalid migration position for trigger recovery.");
        }
        java.util.regex.Pattern create = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+TRIGGER(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)\\b[\\s\\S]*$");
        java.util.regex.Pattern drop = java.util.regex.Pattern.compile(
                "(?is)^\\s*DROP\\s+TRIGGER(?:\\s+IF\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*;?\\s*$");
        String previous = null;
        for (int v = 1; v <= version; v++) {
            String[] statements = STEPS[v - 1];
            int limit = v == version ? ordinal : statements.length;
            for (int i = 0; i < limit; i++) {
                String sql = statements[i];
                java.util.regex.Matcher removed = drop.matcher(sql);
                if (removed.matches() && triggerName.equalsIgnoreCase(removed.group(1))) {
                    previous = null;
                    continue;
                }
                java.util.regex.Matcher created = create.matcher(sql);
                if (created.matches() && triggerName.equalsIgnoreCase(created.group(1))) previous = sql;
            }
        }
        return previous;
    }

    static String nextMySqlTriggerDefinition(int version, int ordinal, String triggerName)
            throws SQLException {
        if (version < 1 || version > STEPS.length || ordinal < 0 || ordinal >= STEPS[version - 1].length
                || triggerName == null || !triggerName.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new SQLException("Invalid migration position for trigger recovery.");
        }
        java.util.regex.Pattern create = java.util.regex.Pattern.compile(
                "(?is)^\\s*CREATE\\s+TRIGGER(?:\\s+IF\\s+NOT\\s+EXISTS)?\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)\\b[\\s\\S]*$");
        java.util.regex.Pattern drop = java.util.regex.Pattern.compile(
                "(?is)^\\s*DROP\\s+TRIGGER(?:\\s+IF\\s+EXISTS)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*;?\\s*$");
        for (int v = version; v <= STEPS.length; v++) {
            String[] statements = STEPS[v - 1];
            int start = v == version ? ordinal + 1 : 0;
            for (int i = start; i < statements.length; i++) {
                String sql = statements[i];
                java.util.regex.Matcher removed = drop.matcher(sql);
                if (removed.matches() && triggerName.equalsIgnoreCase(removed.group(1))) return null;
                java.util.regex.Matcher created = create.matcher(sql);
                if (created.matches() && triggerName.equalsIgnoreCase(created.group(1))) return sql;
            }
        }
        return null;
    }

    static int currentVersion() { return STEPS.length; }

    /** Legacy SQLite entry point retained for existing migration callers. */
    static void run(Db db, Connection c) throws SQLException {
        run(db, c, SqlDialect.SQLITE);
    }

    private static void runMySqlMigrations(Connection connection) throws SQLException {
        if (connection == null || connection.isClosed() || !connection.getAutoCommit()) {
            throw new SQLException("MySQL/MariaDB migrations require a live auto-commit connection.");
        }
        try (MySqlMigrationLock ignored = MySqlMigrationLock.acquire(connection, 30)) {
            verifyMySqlOnlyPluginTables(connection);
            verifyMySqlTriggerInventory(connection);
            verifyMySqlAuxiliaryObjectInventory(connection);
            List<List<MySqlMigrationJournal.PlannedStatement>> plans =
                    new java.util.ArrayList<>(STEPS.length);
            for (int version = 1; version <= STEPS.length; version++) {
                plans.add(mySqlMigrationPlan(version));
            }
            Map<String, String> triggerTables = expectedTriggerTables();
            expectedMySqlTriggerStatements();
            expectedMySqlIndexDefinitions();
            expectedPostgreSqlColumnDefinitions();
            expectedForeignKeys();
            expectedCheckConstraints();
            expectedKeyConstraints();
            expectedTableNames();

            boolean metaExists;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='meta'");
                 ResultSet rs = query.executeQuery()) {
                metaExists = rs.next();
            }

            int currentVersion;
            if (metaExists) {
                currentVersion = MySqlMigrationJournal.readSchemaVersion(connection);
                if (currentVersion == 0) verifyMySqlEmptyTargetBeforeBootstrap(connection);
            } else {
                verifyMySqlEmptyTargetBeforeBootstrap(connection);
                currentVersion = 0;
            }
            if (currentVersion < 0 || currentVersion > STEPS.length) {
                throw new SQLException("Unsupported MySQL/MariaDB schema version " + currentVersion
                        + "; this plugin supports versions 0.." + STEPS.length + ".");
            }

            boolean journalExists;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() "
                            + "AND table_name='source_economy_migration_journal'");
                 ResultSet rs = query.executeQuery()) {
                journalExists = rs.next();
            }
            if (currentVersion > 0 && !journalExists) {
                throw new SQLException("MySQL/MariaDB schema_version is present but its durable migration journal "
                        + "is missing. Refusing an unsafe upgrade.");
            }
            if (currentVersion > 0 && currentVersion < STEPS.length) {
                rejectActiveClusterNodesBeforeMySqlUpgrade(connection);
            }

            MySqlMigrationJournal.ensureMetaTable(connection);
            MySqlMigrationJournal.ensureJournal(connection);
            MySqlMigrationJournal.validateCatalogBounds(connection, Math.min(STEPS.length, currentVersion + 1));
            if (currentVersion > 0 && currentVersion < STEPS.length) {
                MySqlMigrationJournal.validateAppliedObjects(connection, currentVersion, plans,
                        MySqlMigrationDialect::inspectObject);
            }
            for (int version = currentVersion + 1; version <= STEPS.length; version++) {
                List<MySqlMigrationJournal.PlannedStatement> plan = plans.get(version - 1);
                MySqlMigrationJournal.executeVersion(connection, version, plan,
                        MySqlMigrationDialect::inspectObject,
                        (jdbc, statement) -> MySqlMigrationDialect.executePlannedStatement(
                                jdbc, statement, triggerTables));
                MySqlMigrationJournal.advanceSchemaVersion(connection, version - 1, version);
            }
        }
    }

    /**
     * Serializes PostgreSQL startup/migrations across nodes. A session advisory lock
     * remains held across the per-version commits and is released automatically if
     * the JDBC session is lost.
     */
    static void run(Db db, Connection c, SqlDialect dialect) throws SQLException {
        if (dialect == SqlDialect.MYSQL || dialect == SqlDialect.MARIADB) {
            runMySqlMigrations(c);
            return;
        }
        if (dialect != SqlDialect.POSTGRESQL) {
            runMigrations(db, c, dialect);
            return;
        }
        final int lockClass = 1397040466;
        final int lockObject = 1162104656;
        try (Statement statement = c.createStatement();
             ResultSet rs = statement.executeQuery("SELECT pg_try_advisory_lock(" + lockClass + "," + lockObject + ")")) {
            if (!rs.next() || !rs.getBoolean(1)) {
                throw new SQLException("Another Source Economy node is already migrating this PostgreSQL schema; retry startup after it finishes.");
            }
        }
        Throwable primaryFailure = null;
        try {
            runMigrations(db, c, dialect);
        } catch (SQLException | RuntimeException | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            try (Statement statement = c.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT pg_advisory_unlock(" + lockClass + "," + lockObject + ")")) {
                if (!rs.next() || !rs.getBoolean(1)) {
                    throw new SQLException("PostgreSQL schema migration lock was not held at release time.");
                }
            } catch (SQLException releaseFailure) {
                if (primaryFailure != null) primaryFailure.addSuppressed(releaseFailure);
                else throw releaseFailure;
            }
        }
    }

    /** Schema changes are never applied while another cluster process is marked live. */
    private static void rejectActiveClusterNodesBeforeUpgrade(Connection connection) throws SQLException {
        boolean clusterTableExists;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=current_schema() AND table_name=?")) {
            statement.setString(1, "cluster_nodes");
            try (ResultSet rs = statement.executeQuery()) {
                clusterTableExists = rs.next() && rs.getLong(1) > 0;
            }
        }
        if (!clusterTableExists) return;
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT server_id FROM cluster_nodes "
                     + "WHERE state IN ('ONLINE','DRAINING') ORDER BY server_id LIMIT 1")) {
            if (rs.next()) {
                throw new SQLException("PostgreSQL schema upgrade is blocked while cluster node '"
                        + rs.getString(1) + "' is still marked ONLINE/DRAINING. Stop every Source Economy node cleanly before upgrading the shared schema.");
            }
        }
    }

    static void verifyMySqlOnlyPluginTables(Connection connection) throws SQLException {
        java.util.Set<String> allowed = expectedTableNames().stream()
                .map(name -> name.toLowerCase(java.util.Locale.ROOT))
                .collect(java.util.stream.Collectors.toCollection(java.util.HashSet::new));
        allowed.add("meta");
        allowed.add("source_economy_migration_journal");
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT table_name,table_type FROM information_schema.tables WHERE table_schema=DATABASE()")) {
            while (rs.next()) {
                String name = rs.getString(1);
                String type = rs.getString(2);
                if (name == null || !allowed.contains(name.toLowerCase(java.util.Locale.ROOT))
                        || !"BASE TABLE".equalsIgnoreCase(type)) {
                    throw new SQLException("MySQL/MariaDB database must be dedicated to Source Economy; "
                            + "unexpected schema object '" + name + "' (" + type + ").");
                }
            }
        }
    }

    private static void verifyMySqlTriggerInventory(Connection connection) throws SQLException {
        Map<String, String> expected = new java.util.HashMap<>();
        for (Map.Entry<String, String> entry : MySqlMigrationDialect.collectHistoricalTriggerTables(STEPS).entrySet()) {
            expected.put(entry.getKey(), entry.getValue());
        }
        String query = "SELECT trigger_name,event_object_table FROM information_schema.triggers "
                + "WHERE trigger_schema=DATABASE()";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                String name = rs.getString(1);
                String table = rs.getString(2);
                String expectedTable = name == null ? null
                        : expected.get(name.toLowerCase(java.util.Locale.ROOT));
                if (expectedTable == null || table == null || !expectedTable.equalsIgnoreCase(table)) {
                    throw new SQLException("MySQL/MariaDB target schema contains an unexpected trigger '"
                            + name + "' on table '" + table + "'; refusing migration.");
                }
            }
        }
    }

    /**
     * MySQL routines and scheduled events execute outside the plugin's migration and
     * transaction lifecycle. The remote schema is dedicated to Source Economy, so
     * fail closed if any such object is present rather than allowing hidden writers.
     */
    static void verifyMySqlAuxiliaryObjectInventory(Connection connection) throws SQLException {
        String routines = "SELECT routine_name,routine_type FROM information_schema.routines "
                + "WHERE routine_schema=DATABASE()";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(routines)) {
            if (rs.next()) {
                throw new SQLException("MySQL/MariaDB schema contains an unexpected stored "
                        + rs.getString(2) + " '" + rs.getString(1)
                        + "'; Source Economy requires a dedicated schema without stored routines.");
            }
        }
        String events = "SELECT event_name FROM information_schema.events WHERE event_schema=DATABASE()";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(events)) {
            if (rs.next()) {
                throw new SQLException("MySQL/MariaDB schema contains an unexpected scheduled event '"
                        + rs.getString(1) + "'; Source Economy requires a dedicated schema without scheduled events.");
            }
        }
    }

    private static void verifyMySqlEmptyTargetBeforeBootstrap(Connection connection) throws SQLException {
        boolean metaExists;
        boolean journalExists;
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE()")) {
            java.util.Set<String> names = new java.util.HashSet<>();
            while (rs.next()) names.add(rs.getString(1).toLowerCase(java.util.Locale.ROOT));
            metaExists = names.contains("meta");
            journalExists = names.contains("source_economy_migration_journal");
            java.util.Set<String> allowed = metaExists && journalExists
                    ? expectedTableNames().stream().map(name -> name.toLowerCase(java.util.Locale.ROOT))
                            .collect(java.util.stream.Collectors.toSet())
                    : java.util.Set.of();
            for (String name : names) {
                if ("meta".equals(name) || "source_economy_migration_journal".equals(name)) continue;
                if (!allowed.contains(name)) {
                    throw new SQLException("MySQL/MariaDB target schema is not an empty or recoverable bootstrap; "
                            + "unexpected object '" + name + "'.");
                }
                try (Statement count = connection.createStatement();
                     ResultSet rows = count.executeQuery("SELECT COUNT(*) FROM `" + name + "`")) {
                    if (!rows.next() || rows.getLong(1) != 0) {
                        throw new SQLException("MySQL/MariaDB bootstrap table '" + name
                                + "' contains data without an applied schema version.");
                    }
                }
            }
        }
        if (metaExists) {
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(
                         "SELECT `key` FROM meta WHERE `key`<>'schema_version' LIMIT 1")) {
                if (rs.next()) {
                    throw new SQLException("MySQL/MariaDB meta contains unrelated migration state without a schema "
                            + "version; refusing to adopt key '" + rs.getString(1) + "'.");
                }
            }
        }
    }

    private static void rejectActiveClusterNodesBeforeMySqlUpgrade(Connection connection) throws SQLException {
        boolean clusterTableExists;
        try (java.sql.PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?")) {
            statement.setString(1, "cluster_nodes");
            try (ResultSet rs = statement.executeQuery()) {
                clusterTableExists = rs.next() && rs.getLong(1) > 0;
            }
        }
        if (!clusterTableExists) return;
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT server_id FROM cluster_nodes "
                     + "WHERE state IN ('ONLINE','DRAINING') ORDER BY server_id LIMIT 1")) {
            if (rs.next()) {
                throw new SQLException("MySQL/MariaDB schema upgrade is blocked while cluster node '"
                        + rs.getString(1) + "' is still marked ONLINE/DRAINING. Stop every Source Economy node "
                        + "cleanly before upgrading the shared schema.");
            }
        }
    }

    /**
     * Executes the transactional migration path for SQLite and PostgreSQL.
     * MySQL/MariaDB are dispatched to runMySqlMigrations(), which uses the
     * durable per-statement journal because their DDL implicitly commits.
     */
    private static void runMigrations(Db db, Connection c, SqlDialect dialect) throws SQLException {
        if (dialect != SqlDialect.SQLITE && dialect != SqlDialect.POSTGRESQL) {
            throw new SQLException("The transactional migration path accepts only SQLite and PostgreSQL. "
                    + "MySQL/MariaDB must use the journal-backed runMySqlMigrations path.");
        }
        Map<String, String> triggerTables = dialect == SqlDialect.POSTGRESQL
                ? PostgreSqlMigrationDialect.collectTriggerTables(STEPS) : Map.of();
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT)");
        }
        int cur = 0;
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT value FROM meta WHERE key='schema_version'")) {
            if (rs.next()) {
                try {
                    cur = Integer.parseInt(rs.getString(1));
                } catch (NumberFormatException invalidVersion) {
                    throw new SQLException("Invalid database schema_version; refusing to modify the database.", invalidVersion);
                }
            }
        }
        String installState = dialect == SqlDialect.POSTGRESQL
                ? metaValue(c, "schema_install_state") : null;
        if (cur < 0) throw new SQLException("Negative database schema_version; refusing to modify the database.");
        if (cur > STEPS.length) throw new SQLException("Database schema version " + cur
                + " is newer than this plugin supports (" + STEPS.length + "); upgrade the plugin before opening this database.");
        if (dialect == SqlDialect.POSTGRESQL) {
            if (cur > 0 && cur < STEPS.length) rejectActiveClusterNodesBeforeUpgrade(c);
            if (installState != null && !installState.equals("IN_PROGRESS") && !installState.equals("COMPLETE")) {
                throw new SQLException("Unknown PostgreSQL schema_install_state; refusing to continue migrations.");
            }
            if (cur == 0) {
                if ("COMPLETE".equals(installState)) {
                    throw new SQLException("PostgreSQL schema is marked complete but has no schema version; refusing to reset it.");
                }
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM pg_class c "
                             + "JOIN pg_namespace n ON n.oid=c.relnamespace "
                             + "WHERE n.nspname=current_schema() AND c.relkind IN ('r','p','v','m','S','f') "
                             + "AND c.relname<>'meta'")) {
                    if (!rs.next() || rs.getLong(1) != 0L) {
                        throw new SQLException("PostgreSQL target schema is not empty but has no Source Economy schema version; refusing to adopt unknown tables.");
                    }
                }
                if (installState == null) setMetaValue(c, "schema_install_state", "IN_PROGRESS");
            } else if (cur < STEPS.length && !"IN_PROGRESS".equals(installState)) {
                throw new SQLException("PostgreSQL schema upgrades require a verified native database backup; migration aborted.");
            }
            if (cur == STEPS.length) {
                if (installState == null) {
                    throw new SQLException("PostgreSQL schema has a complete version but no installation completion marker; refusing to trust it.");
                }
                if ("IN_PROGRESS".equals(installState)) setMetaValue(c, "schema_install_state", "COMPLETE");
                return;
            }
        } else if (cur == STEPS.length) {
            return;
        }
        if (cur > 0 && dialect == SqlDialect.SQLITE && db != null) {
            db.backupNow("pre-migration-v" + cur);
        }
        for (int v = cur; v < STEPS.length; v++) {
            c.setAutoCommit(false);
            boolean restoreAutoCommit = true;
            boolean commitAttempted = false;
            try (Statement s = c.createStatement()) {
                for (String sql : STEPS[v]) {
                    if (dialect == SqlDialect.POSTGRESQL
                            && PostgreSqlMigrationDialect.skipExistingTriggerIfRequested(c, sql)) continue;
                    List<String> statements = dialect == SqlDialect.POSTGRESQL
                            ? PostgreSqlMigrationDialect.translate(sql, triggerTables) : List.of(sql);
                    for (String statement : statements) s.execute(statement);
                }
                try (java.sql.PreparedStatement update = c.prepareStatement(
                        "UPDATE meta SET value=? WHERE key='schema_version'")) {
                    update.setString(1, Integer.toString(v + 1));
                    if (update.executeUpdate() == 0) {
                        try (java.sql.PreparedStatement insert = c.prepareStatement(
                                "INSERT INTO meta(key,value) VALUES('schema_version',?)")) {
                            insert.setString(1, Integer.toString(v + 1));
                            if (insert.executeUpdate() != 1) {
                                throw new SQLException("Could not persist schema version " + (v + 1));
                            }
                        }
                    }
                }
                commitAttempted = true;
                c.commit();
            } catch (SQLException | RuntimeException | Error failure) {
                if (commitAttempted) {
                    // A failed COMMIT has an ambiguous outcome. Do not issue further
                    // transaction-control statements or restore auto-commit on this
                    // connection: Db.open() must discard the physical session.
                    restoreAutoCommit = false;
                    failure.addSuppressed(new SQLException(
                            "Migration COMMIT outcome is ambiguous for schema version " + (v + 1)
                                    + "; the connection must be discarded."));
                } else {
                    try {
                        c.rollback();
                    } catch (SQLException rollbackFailure) {
                        restoreAutoCommit = false;
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                throw failure;
            } finally {
                // Never switch auto-commit back on after a failed rollback or an
                // ambiguous COMMIT: JDBC may commit still-pending migration work.
                if (restoreAutoCommit) c.setAutoCommit(true);
            }
        }
        if (dialect == SqlDialect.POSTGRESQL) setMetaValue(c, "schema_install_state", "COMPLETE");
    }

    private static String metaValue(Connection c, String key) throws SQLException {
        try (java.sql.PreparedStatement query = c.prepareStatement("SELECT value FROM meta WHERE key=?")) {
            query.setString(1, key);
            try (ResultSet rs = query.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static void setMetaValue(Connection c, String key, String value) throws SQLException {
        try (java.sql.PreparedStatement update = c.prepareStatement("UPDATE meta SET value=? WHERE key=?")) {
            update.setString(1, value);
            update.setString(2, key);
            if (update.executeUpdate() != 0) return;
        }
        try (java.sql.PreparedStatement insert = c.prepareStatement("INSERT INTO meta(key,value) VALUES(?,?)")) {
            insert.setString(1, key);
            insert.setString(2, value);
            if (insert.executeUpdate() != 1) throw new SQLException("Could not persist migration metadata key " + key);
        }
    }
}
