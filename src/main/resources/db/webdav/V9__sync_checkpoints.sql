-- A revision number by itself can be guessed and can recur after restoring a dump.
-- Issue at most one opaque checkpoint per observed folder revision.
CREATE TABLE public.file_checkpoints (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  owner_id uuid NOT NULL,
  folder_id uuid NOT NULL,
  revision bigint NOT NULL CHECK (revision>=0),
  FOREIGN KEY(owner_id,folder_id) REFERENCES public.file_nodes(owner_id,id) ON DELETE CASCADE,
  UNIQUE(folder_id,revision)
);

-- Pre-upgrade cursors and shared wrappers may refer to the old token format.
DELETE FROM public.file_pages;
DELETE FROM public.file_shared_tokens;

CREATE FUNCTION public.file_disable_sync() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  DELETE FROM public.file_checkpoints WHERE owner_id=OLD.id;
  DELETE FROM public.file_pages WHERE owner_id=OLD.id;
  DELETE FROM public.file_shared_tokens WHERE account_id=OLD.id
    OR folder_id IN (SELECT id FROM public.file_nodes WHERE owner_id=OLD.id);
  RETURN NULL;
END $$;
CREATE TRIGGER file_disable_sync AFTER UPDATE OF enabled ON public.accounts
  FOR EACH ROW WHEN (OLD.enabled AND NOT NEW.enabled) EXECUTE FUNCTION public.file_disable_sync();

CREATE FUNCTION public.file_recover_sync() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  DELETE FROM public.file_checkpoints;
  DELETE FROM public.file_pages;
  DELETE FROM public.file_shared_tokens;
  RETURN NULL;
END $$;
CREATE TRIGGER file_recover_sync AFTER UPDATE OF recovery_epoch ON public.system_state
  FOR EACH ROW WHEN (OLD.recovery_epoch IS DISTINCT FROM NEW.recovery_epoch)
  EXECUTE FUNCTION public.file_recover_sync();
