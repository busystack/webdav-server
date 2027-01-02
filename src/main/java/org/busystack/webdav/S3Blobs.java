package org.busystack.webdav;

import java.io.*;
import java.net.URI;
import java.security.DigestInputStream;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

@Component
@ConditionalOnProperty(name="busystack.storage",havingValue="s3")
final class S3Blobs implements BlobStore, AutoCloseable {
  private final S3Client client;
  private final String bucket;
  private static final int BLOCK=8*1024*1024;

  S3Blobs(@Value("${busystack.s3.endpoint}") URI endpoint,
      @Value("${busystack.s3.region}") String region,
      @Value("${busystack.s3.bucket}") String bucket) {
    this.bucket=bucket;
    client=S3Client.builder().serviceConfiguration(
        software.amazon.awssdk.services.s3.S3Configuration.builder()
            .pathStyleAccessEnabled(true).chunkedEncodingEnabled(false).build())
        .endpointOverride(endpoint)
        .region(Region.of(region)).build();
  }

  @Override public Stored write(UUID key,InputStream input,long expected) throws IOException {
    String path="objects/"+key;
    var checksum=LocalBlobs.checksum();
    byte[] block=new byte[BLOCK];
    int size=input.readNBytes(block,0,BLOCK);
    long length=0;
    if(size==0){
      if(expected>0)throw new EOFException("Short upload");
      client.putObject(r->r.bucket(bucket).key(path).ifNoneMatch("*"),RequestBody.empty());
    } else {
      String upload=client.createMultipartUpload(r->r.bucket(bucket).key(path)).uploadId();
      boolean complete=false;
      try{
        var parts=new ArrayList<CompletedPart>();
        while(size>0){
          if(parts.size()>=10000)throw new IOException("Multipart object limit exceeded");
          length+=size;
          if(expected>=0&&length>expected)throw new IOException("Size mismatch");
          checksum.update(block,0,size);
          int number=parts.size()+1;
          var part=client.uploadPart(r->r.bucket(bucket).key(path).partNumber(number).uploadId(upload),
              RequestBody.fromInputStream(new ByteArrayInputStream(block,0,size),size));
          parts.add(CompletedPart.builder().partNumber(number).eTag(part.eTag()).build());
          size=input.readNBytes(block,0,BLOCK);
        }
        if(expected>=0&&length!=expected)throw new EOFException("Short upload");
        client.completeMultipartUpload(r->r.bucket(bucket).key(path).uploadId(upload).ifNoneMatch("*")
            .multipartUpload(m->m.parts(parts)));
        complete=true;
      }finally{
        if(!complete)client.abortMultipartUpload(r->r.bucket(bucket).key(path).uploadId(upload));
      }
    }
    if(expected>=0&&length!=expected)throw new EOFException("Short upload");
    // Confirm the persisted object independently of provider-specific multipart ETags.
    var stored=LocalBlobs.checksum();
    try(var object=client.getObject(r->r.bucket(bucket).key(path));
        var checked=new DigestInputStream(object,stored)){
      if(checked.transferTo(OutputStream.nullOutputStream())!=length)
        throw new IOException("Incorrect stored length");
    }
    byte[] digest=checksum.digest();
    if(!Arrays.equals(digest,stored.digest()))throw new IOException("Incorrect stored checksum");
    return new Stored(length,HexFormat.of().formatHex(digest));
  }

  @Override public InputStream open(UUID key){
    return client.getObject(r->r.bucket(bucket).key("objects/"+key));
  }

  @Override public void read(UUID key,long start,long count,OutputStream output) throws IOException {
    if(count==0)return;
    try(var input=client.getObject(r->r.bucket(bucket).key("objects/"+key)
        .range("bytes="+start+"-"+(start+count-1)))){
      if(input.response().contentLength()!=count||input.transferTo(output)!=count)
        throw new EOFException("Partial object response");
    }
  }

  @Override public void remove(UUID key){
    String path = "objects/" + key;
    // A process can exit after CreateMultipartUpload but before recording the
    // returned ID. The committed staging row still owns this immutable key.
    // Never abort another staging operation, even if a provider ignores prefix.
    for (var page : client.listMultipartUploadsPaginator(r -> r.bucket(bucket).prefix(path))) {
      for (var pending : page.uploads()) {
        if (!path.equals(pending.key())) continue;
        try {
          client.abortMultipartUpload(r -> r.bucket(bucket).key(path).uploadId(pending.uploadId()));
        } catch (S3Exception error) {
          if (error.statusCode() != 404) throw error;
        }
      }
    }
    client.deleteObject(r -> r.bucket(bucket).key(path));
  }

  @Override public void close(){client.close();}
}
