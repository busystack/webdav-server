ALTER TABLE public.file_nodes ADD COLUMN dead bytea;
ALTER TABLE public.file_changes ADD COLUMN dead bytea;
ALTER TABLE public.file_changes ADD COLUMN folder_revision bigint;
CREATE INDEX file_changes_latest ON public.file_changes(parent_id,name,revision DESC);
CREATE TABLE public.file_pages (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  owner_id uuid NOT NULL,
  folder_id uuid NOT NULL,
  from_revision bigint NOT NULL CHECK (from_revision >= 0),
  through_revision bigint NOT NULL CHECK (through_revision >= from_revision),
  initial boolean NOT NULL CHECK (NOT initial OR from_revision=0),
  last_name text COLLATE "C" NOT NULL CHECK (last_name <> ''),
  expires_at timestamptz NOT NULL DEFAULT now()+interval '24 hours',
  FOREIGN KEY (owner_id,folder_id) REFERENCES public.file_nodes(owner_id,id) ON DELETE CASCADE,
  UNIQUE (owner_id,folder_id,from_revision,through_revision,initial,last_name)
);
CREATE INDEX file_pages_expiry ON public.file_pages(expires_at);
