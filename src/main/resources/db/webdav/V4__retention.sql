ALTER TABLE public.file_nodes ADD COLUMN purged_at timestamptz;
ALTER TABLE public.file_nodes ADD CHECK (purged_at IS NULL OR deleted_at IS NOT NULL);
ALTER TABLE public.file_versions ALTER COLUMN object_id DROP NOT NULL;
ALTER TABLE public.file_versions ADD COLUMN purged_bytes bigint CHECK(purged_bytes>=0);
ALTER TABLE public.file_versions ADD CHECK ((object_id IS NULL)=(purged_bytes IS NOT NULL));
CREATE INDEX file_trash ON public.file_nodes(owner_id,deleted_at) WHERE deleted_at IS NOT NULL AND purged_at IS NULL;
CREATE TABLE public.file_downloads (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  object_id uuid NOT NULL REFERENCES public.file_objects(id),
  expires_at timestamptz NOT NULL DEFAULT now()+interval '24 hours'
);
CREATE INDEX file_download_object ON public.file_downloads(object_id,expires_at);
