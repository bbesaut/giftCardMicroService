-- Existing gift cards predate this column: the real creation time isn't recoverable, so they are
-- backfilled with the migration's run time as an approximate creation date. New rows get the actual
-- creation time from the GiftCard constructor, same pattern as Merchant.createdAt.
ALTER TABLE gift_card ADD COLUMN IF NOT EXISTS created_at TIMESTAMP NOT NULL DEFAULT now();
