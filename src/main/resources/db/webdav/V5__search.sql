ALTER TABLE public.file_nodes ADD COLUMN label text;
UPDATE public.file_nodes SET label=(xpath('string(/d:prop/d:displayname)',
  xmlparse(document convert_from(dead,'UTF8')),ARRAY[ARRAY['d','DAV:']]))[1]::text
WHERE dead IS NOT NULL AND xpath_exists('/d:prop/d:displayname',
  xmlparse(document convert_from(dead,'UTF8')),ARRAY[ARRAY['d','DAV:']]);
CREATE INDEX file_search_children ON public.file_nodes(owner_id,parent_id,id)
  WHERE deleted_at IS NULL;
CREATE INDEX file_search_name ON public.file_nodes(owner_id,(COALESCE(label,name) COLLATE "C"))
  WHERE deleted_at IS NULL;
CREATE INDEX file_search_length ON public.file_objects(owner_id,bytes) WHERE state='PUBLISHED';
CREATE INDEX file_search_modified ON public.file_versions(owner_id,created_at);
