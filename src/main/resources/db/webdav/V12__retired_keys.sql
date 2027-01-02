-- Only keys removed by our own collector are eligible. This queue is independent
-- of accounts, quota, retained versions and the inventory of published objects.
CREATE TABLE public.file_retired_keys (
  id uuid PRIMARY KEY,
  recheck_at timestamptz NOT NULL
);
CREATE INDEX file_retired_due ON public.file_retired_keys(recheck_at);

-- A delayed collector takes FOR UPDATE for the duration of its physical delete.
-- An attempted key reuse must either fail or wait for that delete to finish.
-- A lease-lost writer may still request immediate idempotent cleanup.
CREATE FUNCTION public.fence_retired_file_key() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
  IF NEW.state <> 'CLEANUP' AND EXISTS (
    SELECT FROM public.file_retired_keys WHERE id=NEW.id FOR KEY SHARE
  ) THEN
    RAISE EXCEPTION 'Object key is retired' USING ERRCODE='unique_violation';
  END IF;
  RETURN NULL;
END;
$$;
CREATE TRIGGER file_retired_key_fence AFTER INSERT OR UPDATE OF id, state
  ON public.file_objects FOR EACH ROW EXECUTE FUNCTION public.fence_retired_file_key();
