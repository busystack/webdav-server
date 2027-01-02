CREATE OR REPLACE FUNCTION public.file_group_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE affected_folder uuid;
BEGIN
  FOR affected_folder IN SELECT n.id FROM public.file_nodes n WHERE EXISTS
    (SELECT FROM public.file_grants g WHERE g.folder_id=n.id AND g.principal_id IN (OLD.group_id,NEW.group_id))
    ORDER BY n.id FOR UPDATE LOOP
    UPDATE public.file_nodes SET access_epoch=gen_random_uuid() WHERE id=affected_folder;
    DELETE FROM public.file_shared_tokens WHERE folder_id=affected_folder;
  END LOOP;
  RETURN NULL;
END $$;
