-- Never infer validation from a user-declared MIME type or a pre-existing suffix.
-- This flag attests to the immutable object's bytes and follows retained references.
ALTER TABLE public.file_objects ADD COLUMN verified_text boolean NOT NULL DEFAULT false;
