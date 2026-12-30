-- Migration: generalize upload_tokens into transfer_tokens so one-time
-- bearer tokens cover both agent uploads and agent downloads.
-- Existing upload tokens keep direction = 'upload'.

ALTER TABLE upload_tokens ADD COLUMN IF NOT EXISTS direction VARCHAR(16) NOT NULL DEFAULT 'upload';
ALTER TABLE upload_tokens RENAME TO transfer_tokens;
ALTER INDEX IF EXISTS idx_upload_tokens_expires_at RENAME TO idx_transfer_tokens_expires_at;
