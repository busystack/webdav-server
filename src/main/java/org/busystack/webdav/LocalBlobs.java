package org.busystack.webdav;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="busystack.storage",havingValue="filesystem",matchIfMissing=true)
final class LocalBlobs implements BlobStore {
  private final Path root;

  LocalBlobs(@Value("${busystack.files:/var/lib/busystack}") Path root) throws IOException {
    this.root=root.toRealPath();
    if(!Files.isDirectory(this.root)||!Files.isWritable(this.root))throw new IOException("Storage unavailable");
  }

  private void syncDirectory() throws IOException {
    try(var directory=FileChannel.open(root,StandardOpenOption.READ)){ directory.force(true); }
  }

  static MessageDigest checksum(){
    try{return MessageDigest.getInstance("SHA-256");}
    catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
  }

  @Override public Stored write(UUID key,InputStream input,long expected) throws IOException {
    var hash=checksum();
    Path temporary=root.resolve(key+".part");
    long length=0;
    try(var file=FileChannel.open(temporary,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
      byte[] buffer=new byte[65536];
      for(int n;(n=input.read(buffer))!=-1;){
        length=Math.addExact(length,n);
        if(expected>=0&&length>expected)throw new IOException("Size mismatch");
        hash.update(buffer,0,n);
        ByteBuffer data=ByteBuffer.wrap(buffer,0,n);
        while(data.hasRemaining())file.write(data);
      }
      if(expected>=0&&length!=expected)throw new EOFException("Short upload");
      file.force(true);
    }
    // Both directory entries are on one filesystem. A hard link never replaces a prior object.
    Files.createLink(root.resolve(key.toString()),temporary);
    Files.delete(temporary);
    syncDirectory();
    return new Stored(length,HexFormat.of().formatHex(hash.digest()));
  }

  @Override public InputStream open(UUID key)throws IOException{
    return Files.newInputStream(root.resolve(key.toString()),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);
  }

  @Override public void read(UUID key,long start,long count,OutputStream output) throws IOException {
    try(var file=FileChannel.open(root.resolve(key.toString()),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
      file.position(start);
      var data=ByteBuffer.allocate(65536);
      while(count>0){
        data.clear().limit((int)Math.min(count,data.capacity()));
        int n=file.read(data);
        if(n<0)throw new EOFException("Object truncated");
        output.write(data.array(),0,n);
        count-=n;
      }
    }
  }

  @Override public void remove(UUID key)throws IOException{
    Files.deleteIfExists(root.resolve(key+".part"));
    Files.deleteIfExists(root.resolve(key.toString()));
    syncDirectory();
  }
}
