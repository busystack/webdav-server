-- A STAGING file_objects row owns the reservation. A PATCH writes a separate
-- zero-reservation immutable object. Only a committed segment advances received.
CREATE TABLE public.file_uploads (
  id uuid PRIMARY KEY,
  owner_id uuid NOT NULL,
  target text NOT NULL,
  metadata text NOT NULL,
  parent_id uuid NOT NULL,
  node_id uuid,
  previous_version uuid,
  received bigint NOT NULL DEFAULT 0 CHECK(received>=0),
  lease uuid,
  lease_until timestamptz,
  FOREIGN KEY(owner_id,id) REFERENCES public.file_objects(owner_id,id) ON DELETE CASCADE,
  CHECK((lease IS NULL)=(lease_until IS NULL))
);

CREATE TABLE public.file_segments (
  upload_id uuid NOT NULL REFERENCES public.file_uploads(id) ON DELETE CASCADE,
  start_at bigint NOT NULL CHECK(start_at>=0),
  length bigint NOT NULL CHECK(length>0),
  checksum text NOT NULL CHECK(length(checksum)=64),
  object_id uuid NOT NULL UNIQUE,
  PRIMARY KEY(upload_id,start_at)
);
