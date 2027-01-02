package org.busystack.webdav;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** One attempt per JVM. Run only inside the disposable checkpoint fixture. */
public final class StorageOperation {
  public static void main(String[] args) throws Exception {
    var key = UUID.fromString(args[1]);
    var bytes = Path.of(args[2]);
    if (args[0].equals("local")) {
      attempt(new LocalBlobs(Path.of(args[4])), key, bytes, args[3]);
    } else {
      try (var store = new S3Blobs(URI.create(args[4]), "garage", "objects")) {
        attempt(store, key, bytes, args[3]);
      }
    }
  }

  static void attempt(BlobStore store, UUID key, Path path, String action) throws Exception {
    switch (action) {
      case "remove" -> {
        store.remove(key);
        store.remove(key);
      }
      case "empty" -> store.write(key, InputStream.nullInputStream(), 0);
      case "write", "short", "exit" -> {
        try (var input = Files.newInputStream(path)) {
          store.write(key, input, Files.size(path) + (action.equals("short") ? 1 : 0));
        }
      }
      default -> throw new IllegalArgumentException("Unknown operation");
    }
    if (action.equals("exit")) Runtime.getRuntime().halt(59);
    System.out.println("acknowledged");
  }
}
