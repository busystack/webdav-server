-- Preserve historical revision dates while tracking per-URL validators.
ALTER TABLE public.file_nodes ADD COLUMN mapped_at timestamptz;
ALTER TABLE public.file_changes ADD COLUMN mapped_at timestamptz;
