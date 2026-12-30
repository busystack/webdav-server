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
