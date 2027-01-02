package org.busystack.webdav;

import static org.assertj.core.api.Assertions.*;

import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {
    "busystack.storage=s3",
    "busystack.s3.endpoint=${GARAGE_ENDPOINT}",
    "busystack.s3.region=garage",
    "busystack.s3.bucket=objects"
})
class GarageIT extends FileTreeIT {
  @Autowired BlobStore store;
  @Autowired FileTree tree;

  @Test
  void cleanupRecoversAnUnrecordedMultipartIdWithoutTouchingAnotherUpload() {
    var key = UUID.randomUUID();
    String path = "objects/" + key;
    String neighbor = path + "-active";
    try (var backend = software.amazon.awssdk.services.s3.S3Client.builder()
        .endpointOverride(java.net.URI.create(System.getenv("GARAGE_ENDPOINT")))
        .region(software.amazon.awssdk.regions.Region.of("garage"))
        .forcePathStyle(true).build()) {
      String active = backend.createMultipartUpload(b -> b.bucket("objects").key(neighbor)).uploadId();
      try {
        String interrupted = backend.createMultipartUpload(b -> b.bucket("objects").key(path)).uploadId();
        assertThat(backend.listMultipartUploads(b -> b.bucket("objects").prefix(path)).uploads())
            .anyMatch(upload -> interrupted.equals(upload.uploadId()));
        jdbc.update("""
            INSERT INTO public.file_objects(id,owner_id,bytes,state,deadline)
            VALUES (?,?,0,'CLEANUP',now()-interval '2 days')
            """,key,alice);
        tree.cleanup();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_objects WHERE id=?",Integer.class,key))
            .isZero();
        var remaining = backend.listMultipartUploads(b -> b.bucket("objects").prefix(path)).uploads();
        assertThat(remaining).noneMatch(upload -> interrupted.equals(upload.uploadId()))
            .anyMatch(upload -> active.equals(upload.uploadId()));

        // An earlier CreateMultipartUpload reaches the provider after the
        // successful exact-key sweep. The original writer never returns.
        String delayed = backend.createMultipartUpload(b -> b.bucket("objects").key(path)).uploadId();
        tree.cleanup();
        assertThat(backend.listMultipartUploads(b -> b.bucket("objects").prefix(path)).uploads())
            .anyMatch(upload -> delayed.equals(upload.uploadId()));
        assertThat(jdbc.update("UPDATE public.file_retired_keys SET recheck_at=now() WHERE id=?",key)).isOne();
        tree.cleanup();
        assertThat(backend.listMultipartUploads(b -> b.bucket("objects").prefix(path)).uploads())
            .noneMatch(upload -> delayed.equals(upload.uploadId()))
            .anyMatch(upload -> active.equals(upload.uploadId()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_retired_keys WHERE id=?",
            Integer.class,key)).isZero();
      } finally {
        backend.abortMultipartUpload(b -> b.bucket("objects").key(neighbor).uploadId(active));
      }
    }
  }

  @Override @Test
  void streamConditionLockAndRetainedQuota() throws Exception {
    assertThat(store).isInstanceOf(S3Blobs.class);
    super.streamConditionLockAndRetainedQuota();
    var key = UUID.randomUUID();
    var bytes = new byte[9 * 1024 * 1024 + 19];
    new Random(731).nextBytes(bytes);
    var result = store.write(key, new ByteArrayInputStream(bytes), bytes.length);
    assertThat(result.bytes()).isEqualTo(bytes.length);
    assertThat(result.checksum()).isEqualTo(HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
    var range = new ByteArrayOutputStream();
    int start = 8 * 1024 * 1024 - 12;
    store.read(key, start, 33, range);
    assertThat(range.toByteArray()).isEqualTo(Arrays.copyOfRange(bytes, start, start + 33));
    store.remove(key);
    store.remove(key);
    var empty = UUID.randomUUID();
    assertThat(store.write(empty, InputStream.nullInputStream(), 0).bytes()).isZero();
    store.remove(empty);
    assertThatThrownBy(() -> store.write(UUID.randomUUID(),
        new ByteArrayInputStream(bytes), bytes.length + 1)).isInstanceOf(EOFException.class);
  }
}
