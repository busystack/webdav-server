CREATE TABLE public.file_nodes (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  owner_id uuid NOT NULL REFERENCES public.accounts(id),
  parent_id uuid,
  name text COLLATE "C" NOT NULL,
  folder boolean NOT NULL,
  revision bigint NOT NULL DEFAULT 0,
  current_version uuid,
  deleted_at timestamptz,
  UNIQUE(owner_id,id),
  FOREIGN KEY(owner_id,parent_id) REFERENCES public.file_nodes(owner_id,id),
  CHECK ((parent_id IS NULL AND name='' AND folder AND deleted_at IS NULL) OR
         (parent_id IS NOT NULL AND octet_length(name) BETWEEN 1 AND 255 AND parent_id<>id)),
  CHECK (NOT folder OR current_version IS NULL)
);
CREATE UNIQUE INDEX file_siblings ON public.file_nodes(owner_id,parent_id,name)
    NULLS NOT DISTINCT WHERE deleted_at IS NULL;

CREATE TABLE public.file_quota (
  owner_id uuid PRIMARY KEY REFERENCES public.accounts(id),
  used bigint NOT NULL DEFAULT 0 CHECK(used>=0),
  reserved bigint NOT NULL DEFAULT 0 CHECK(reserved>=0),
  quota bigint NOT NULL CHECK(quota>=0),
  CHECK (used<=quota-reserved)
);
CREATE TABLE public.file_objects (
  id uuid PRIMARY KEY,
  owner_id uuid NOT NULL REFERENCES public.accounts(id),
  bytes bigint NOT NULL CHECK(bytes>=0),
  state text NOT NULL CHECK(state IN ('STAGING','PUBLISHED','CLEANUP')),
  checksum text,
  deadline timestamptz,
  CHECK ((state='PUBLISHED')=(deadline IS NULL)),
  CHECK (state<>'PUBLISHED' OR (checksum IS NOT NULL AND length(checksum)=64)),
  UNIQUE(owner_id,id)
);
CREATE INDEX file_staging ON public.file_objects(deadline) WHERE state<>'PUBLISHED';
CREATE TABLE public.file_versions (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  owner_id uuid NOT NULL,
  node_id uuid NOT NULL,
  object_id uuid NOT NULL,
  media_type text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  FOREIGN KEY(owner_id,node_id) REFERENCES public.file_nodes(owner_id,id),
  FOREIGN KEY(owner_id,object_id) REFERENCES public.file_objects(owner_id,id),
  UNIQUE(node_id,id)
);
ALTER TABLE public.file_nodes ADD FOREIGN KEY (id,current_version) REFERENCES public.file_versions(node_id,id);
CREATE INDEX file_history ON public.file_versions(node_id,created_at DESC);
CREATE INDEX file_object_references ON public.file_versions(object_id);

CREATE TABLE public.file_changes (
  parent_id uuid NOT NULL REFERENCES public.file_nodes(id),
  revision bigint NOT NULL,
  name text NOT NULL,
  node_id uuid REFERENCES public.file_nodes(id),
  version_id uuid REFERENCES public.file_versions(id),
  PRIMARY KEY(parent_id,revision)
);
CREATE TABLE public.file_locks (
  token uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  root_id uuid NOT NULL REFERENCES public.file_nodes(id),
  holder uuid NOT NULL REFERENCES public.accounts(id),
  owner_xml bytea,
  shared boolean NOT NULL,
  recursive boolean NOT NULL,
  expires_at timestamptz NOT NULL
);
CREATE INDEX file_active_locks ON public.file_locks(root_id,expires_at);
