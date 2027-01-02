package org.busystack.webdav;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.util.HexFormat;
import java.util.Locale;
import org.busystack.dav.protocol.DavException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** A separate, closed media profile for deployments that must verify every accepted file type. */
@Component
final class UploadPolicy {
  static final String TEXT="text/plain;charset=UTF-8";
  static final long MAX_TEXT=25L*1024*1024;
  private final boolean text;

  UploadPolicy(@Value("${busystack.upload.profile:opaque}") String profile){
    text=switch(profile){
      case "opaque" -> false;
      case "utf8-text" -> true;
      default -> throw new IllegalArgumentException("Unknown upload profile");
    };
  }

  boolean textOnly(){return text;}

  void size(long bytes){
    if(text&&bytes>MAX_TEXT)throw new DavException(413,null);
  }

  void name(String name){
    if(text&&(name.length()<=4||!name.toLowerCase(Locale.ROOT).endsWith(".txt")))
      throw new DavException(403,null);
  }

  void admit(String name,long bytes,String contentType){
    if(!text)return;
    name(name);
    size(bytes);
    if(contentType!=null&&!contentType.trim().matches(
        "(?i)text/plain(?:[ \\t]*;[ \\t]*charset=(?:UTF-8|\\\"UTF-8\\\"))?"))
      throw new DavException(415,null);
  }

  // A segment may end in the middle of a character. Inspect the complete
  // immutable object after assembly and before releasing the writer's pin.
  void verify(BlobStore store,java.util.UUID id,BlobStore.Stored staged)throws IOException{
    if(!text)return;
    size(staged.bytes());
    var hash=LocalBlobs.checksum();
    try(var stream=new DigestInputStream(store.open(id),hash);
        var reader=new InputStreamReader(stream,StandardCharsets.UTF_8.newDecoder())){
      var block=new char[8192];
      long characters=0;
      for(int n;(n=reader.read(block))!=-1;){
        if((characters+=n)>staged.bytes())throw new IOException("Staged file length mismatch");
        for(int i=0;i<n;i++){
          char c=block[i];
          if(Character.isISOControl(c)&&c!='\r'&&c!='\n'&&c!='\t')
            throw new DavException(415,null);
        }
      }
    }catch(CharacterCodingException malformed){throw new DavException(415,null);}
    if(!HexFormat.of().formatHex(hash.digest()).equals(staged.checksum()))
      throw new IOException("Staged file integrity mismatch");
  }
}
