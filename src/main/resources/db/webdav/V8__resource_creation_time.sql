-- No previous migration stored a node's birth time. In particular the
-- current version timestamp changes with PUT and does not date a folder.
-- Set the default only for subsequent inserts, leaving prior nodes unknown.
ALTER TABLE public.file_nodes ADD COLUMN born_at timestamptz;
ALTER TABLE public.file_nodes ALTER COLUMN born_at SET DEFAULT clock_timestamp();
CREATE INDEX file_search_creation ON public.file_nodes(owner_id, born_at)
  WHERE deleted_at IS NULL AND born_at IS NOT NULL;
