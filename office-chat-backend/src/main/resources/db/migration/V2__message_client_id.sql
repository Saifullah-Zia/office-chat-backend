-- The sender app's own id for each message, so a send retried after a lost connection
-- returns the first copy instead of saving a duplicate. Unique per sender; old rows stay NULL
-- (NULLs never clash in a unique index).
ALTER TABLE messages ADD COLUMN IF NOT EXISTS client_id varchar(64);
CREATE UNIQUE INDEX IF NOT EXISTS uk_messages_sender_client_id ON messages (sender_id, client_id);
