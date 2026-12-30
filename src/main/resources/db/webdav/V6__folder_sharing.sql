ALTER TABLE public.file_nodes ADD COLUMN access_epoch uuid NOT NULL DEFAULT gen_random_uuid();
CREATE TABLE public.file_grants (
  folder_id uuid NOT NULL REFERENCES public.file_nodes(id) ON DELETE CASCADE,
  principal_id uuid NOT NULL REFERENCES public.dav_principals(id),
  writable boolean NOT NULL,
  position integer NOT NULL CHECK(position BETWEEN 0 AND 999),
  PRIMARY KEY(folder_id,principal_id),
  UNIQUE(folder_id,position)
);
CREATE INDEX file_grants_principal ON public.file_grants(principal_id,folder_id);
CREATE VIEW public.file_effective_access AS
  SELECT g.folder_id,a.account_id,bool_or(g.writable) AS writable
  FROM public.file_grants g JOIN (
    SELECT id AS principal_id,id AS account_id FROM public.accounts WHERE enabled
    UNION ALL
    SELECT m.group_id,m.account_id FROM public.sharing_group_members m
      JOIN public.accounts a ON m.account_id=a.id AND a.enabled
  ) a USING(principal_id) GROUP BY g.folder_id,a.account_id;
CREATE TABLE public.file_shared_tokens (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  folder_id uuid NOT NULL REFERENCES public.file_nodes(id) ON DELETE CASCADE,
  account_id uuid NOT NULL REFERENCES public.accounts(id) ON DELETE CASCADE,
  epoch uuid NOT NULL,
  internal_token text NOT NULL,
  expires_at timestamptz NOT NULL DEFAULT now()+interval '30 days',
  UNIQUE(folder_id,account_id,epoch,internal_token)
);
CREATE INDEX file_shared_tokens_expiry ON public.file_shared_tokens(expires_at);
CREATE FUNCTION public.file_group_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE folder uuid;
BEGIN
  FOR folder IN SELECT n.id FROM public.file_nodes n WHERE EXISTS
    (SELECT FROM public.file_grants g WHERE g.folder_id=n.id AND g.principal_id IN (OLD.group_id,NEW.group_id))
    ORDER BY n.id FOR UPDATE LOOP
    UPDATE public.file_nodes SET access_epoch=gen_random_uuid() WHERE id=folder;
    DELETE FROM public.file_shared_tokens WHERE folder_id=folder;
  END LOOP;
  RETURN NULL;
END $$;
CREATE TRIGGER file_acl_membership AFTER INSERT OR DELETE OR UPDATE ON public.sharing_group_members
  FOR EACH ROW EXECUTE FUNCTION public.file_group_change();
