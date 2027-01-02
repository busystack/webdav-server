package org.busystack.webdav;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

interface BlobStore {
  record Stored(long bytes,String checksum) {}
  Stored write(UUID key,InputStream input,long expected) throws IOException;
  InputStream open(UUID key) throws IOException;
  void read(UUID key,long start,long count,OutputStream output) throws IOException;
  void remove(UUID key) throws IOException;
}
