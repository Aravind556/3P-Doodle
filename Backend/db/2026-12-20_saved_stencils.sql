-- Saved stencils: the lines, the mask and a small preview. Safe to run more than once.
-- Matches Model/SavedStencil.java; Hibernate (ddl-auto: update) would create the table too, but
-- without row level security, which keeps it out of Supabase's public API. The backend is not
-- affected by it, because it connects as the owner of the table.
BEGIN;

CREATE TABLE IF NOT EXISTS saved_stencils (
    id          uuid PRIMARY KEY,
    user_id     uuid NOT NULL,
    sketch_json text NOT NULL,
    mask        text,
    preview     text NOT NULL,
    created_at  timestamp(6) with time zone NOT NULL
);
ALTER TABLE saved_stencils ADD COLUMN IF NOT EXISTS mask text;
CREATE INDEX IF NOT EXISTS idx_saved_stencils_user ON saved_stencils (user_id, created_at);
ALTER TABLE saved_stencils ENABLE ROW LEVEL SECURITY;

COMMIT;
