package org.busystack.webdav;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.busystack.dav.config.DeploymentProperties;
import org.busystack.dav.http.HttpDateValues;
import org.busystack.dav.protocol.DavException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.json.JsonMapper;

/** tus transfer and explicit DAV publication. An uncommitted segment is never readable. */
@Controller
@RequestMapping("/api/v1/uploads")
class Uploads {
  private static final String TUS="1.0.0";
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final FileTree files;
  private final BlobStore blobs;
  private final DeploymentProperties deployment;

  Uploads(JdbcTemplate db,TransactionTemplate tx,FileTree files,BlobStore blobs,
      DeploymentProperties deployment){
    this.db=db;this.tx=tx;this.files=files;this.blobs=blobs;this.deployment=deployment;
  }

  record Upload(FileTree.Ticket ticket,String target,String metadata,long size,long offset,Instant expiry) {}
  record Segment(UUID key,long length,String checksum) {}

  private Upload active(UUID owner,UUID id){
    var rows=db.query("""
        SELECT u.*,o.bytes,o.deadline FROM public.file_uploads u JOIN public.file_objects o USING(id,owner_id)
        WHERE u.id=? AND u.owner_id=? AND o.state='STAGING' AND o.deadline>clock_timestamp()
        """,(rs,n)->new Upload(new FileTree.Ticket(id,rs.getObject("parent_id",UUID.class),
            rs.getObject("node_id",UUID.class),rs.getObject("previous_version",UUID.class)),
            rs.getString("target"),rs.getString("metadata"),rs.getLong("bytes"),
            rs.getLong("received"),rs.getTimestamp("deadline").toInstant()),id,owner);
    if(rows.isEmpty())throw new DavException(404,null);
    return rows.getFirst();
  }

  static long number(HttpServletRequest request,String header){
    String value=request.getHeader(header);
    if(value==null||!value.matches("[0-9]+")||Collections.list(request.getHeaders(header)).size()!=1)
      throw new DavException(400,null);
    try{return Long.parseLong(value);}
    catch(NumberFormatException invalid){throw new DavException(400,null);}
  }

  private Upload create(UUID owner,HttpServletRequest r){
    long length=number(r,"Upload-Length");
    if(r.getHeader("Upload-Defer-Length")!=null||r.getContentLengthLong()>0)throw new DavException(400,null);
    String metadata=Objects.requireNonNullElse(r.getHeader("Upload-Metadata"),"");
    if(metadata.length()>8192||Collections.list(r.getHeaders("Upload-Metadata")).size()>1)
      throw new DavException(400,null);
    var fields=new HashMap<String,byte[]>();
    if(!metadata.isEmpty())for(String pair:metadata.split(",",-1)){
      String[] field=pair.strip().split(" ",-1);
      if(field.length>2||!field[0].matches("[!-+\\--~]+")||fields.containsKey(field[0]))
        throw new DavException(400,null);
      try{fields.put(field[0],field.length==2?Base64.getDecoder().decode(field[1]):new byte[0]);}
      catch(IllegalArgumentException invalid){throw new DavException(400,null);}
    }
    String url=r.getHeader("Destination");
    if(fields.containsKey("target")){
      if(url!=null)throw new DavException(400,null);
      var encoded=fields.get("target");
      for(byte ch:encoded)if(ch<33||ch>126)throw new DavException(400,null);
      url=new String(encoded,StandardCharsets.US_ASCII);
    }
    if(url==null||url.endsWith("/")||Collections.list(r.getHeaders("Destination")).size()>1)
      throw new DavException(400,null);
    var path=files.path(url);
    return tx.execute(status->{
      var ticket=files.prepare(owner,path,r,length,false);
      db.update("""
          INSERT INTO public.file_uploads(id,owner_id,target,metadata,parent_id,node_id,previous_version)
          VALUES (?,?,?,?,?,?,?)
          """,ticket.object(),owner,files.href(path,false),metadata,ticket.parent(),ticket.node(),ticket.version());
      return active(owner,ticket.object());
    });
  }

  @RequestMapping(value={"", "/", "/{id}", "/{id}/publish"},
      method=org.springframework.web.bind.annotation.RequestMethod.OPTIONS)
  void options(@PathVariable(required=false) String id,Authentication auth,
      HttpServletRequest request,HttpServletResponse response)throws IOException{
    transfer(id,auth,request,response);
  }

  @RequestMapping({"", "/", "/{id}", "/{id}/publish"})
  void transfer(@PathVariable(required=false) String id,Authentication auth,
      HttpServletRequest r,HttpServletResponse response)throws IOException{
    var owner=UUID.fromString(auth.getName());
    boolean publish=r.getRequestURI().endsWith("/publish");
    response.setHeader("Cache-Control","no-store");
    try{
      if(Collections.list(r.getHeaders("X-HTTP-Method-Override")).size()>1)throw new DavException(400,null);
      var method=Objects.requireNonNullElse(r.getHeader("X-HTTP-Method-Override"),r.getMethod());
      if(!r.getMethod().equals("POST")&&!method.equals(r.getMethod()))throw new DavException(400,null);
      String allowed=publish?"OPTIONS, POST":id==null?"OPTIONS, POST":"OPTIONS, HEAD, PATCH, DELETE";
      if(!method.equals("PATCH")&&(r.getContentLengthLong()>0||r.getInputStream().read()!=-1))
        throw new DavException(415,null);
      if(method.equals("OPTIONS")){
        response.setHeader("Allow",allowed);
        if(!publish){
          response.setHeader("Tus-Version",TUS);
          response.setHeader("Tus-Extension","creation,expiration,termination");
        }
        response.setStatus(204);return;
      }
      if(!publish){
        response.setHeader("Tus-Resumable",TUS);
        if(!Collections.list(r.getHeaders("Tus-Resumable")).equals(List.of(TUS))){
          response.setHeader("Tus-Version",TUS);throw new DavException(412,null);
        }
      }
      if(method.equals("POST")!=(id==null||publish)
          ||!Set.of("POST","HEAD","PATCH","DELETE").contains(method)){
        response.setHeader("Allow",allowed);
        throw new DavException(405,null);
      }
      if(id==null){
        var upload=create(owner,r);
        response.setHeader("Location",deployment.publicBaseUrl()+"/api/v1/uploads/"+upload.ticket().object());
        response.setHeader("Upload-Expires",HttpDateValues.format(upload.expiry()));
        response.setStatus(201);return;
      }
      UUID key;
      try{key=UUID.fromString(id);if(!key.toString().equals(id))throw new IllegalArgumentException();}
      catch(IllegalArgumentException invalid){throw new DavException(404,null);}
      if(publish){
        var result=publish(owner,key,r);
        response.setHeader("ETag",result.tag());
        response.setStatus(result.created()?201:204);return;
      }
      var current=active(owner,key);
      response.setHeader("Upload-Expires",HttpDateValues.format(current.expiry()));
      switch(method){
        case "HEAD" -> {
          response.setHeader("Upload-Length",Long.toString(current.size()));
          response.setHeader("Upload-Offset",Long.toString(current.offset()));
          if(!current.metadata().isEmpty())response.setHeader("Upload-Metadata",current.metadata());
          response.setStatus(200);
        }
        case "PATCH" -> {
          FilesController.uncoded(r,response);
          if(Collections.list(r.getHeaders("Content-Type")).size()!=1
              ||!"application/offset+octet-stream".equalsIgnoreCase(r.getContentType()))
            throw new DavException(415,null);
          long offset=number(r,"Upload-Offset");
          if(offset!=current.offset())throw new DavException(409,null);
          if(r.getContentLengthLong()>current.size()-offset)throw new DavException(413,null);
          response.setHeader("Upload-Offset",Long.toString(append(owner,current,r)));
          response.setStatus(204);
        }
        case "DELETE" -> {
          tx.executeWithoutResult(status->{claim(owner,key,current.offset(),UUID.randomUUID());forget(key);});
          response.setStatus(204);
        }
        default -> throw new DavException(405,null);
      }
    }catch(DavException rejected){
      problem(response,rejected.status());
    }catch(IOException|UncheckedIOException|software.amazon.awssdk.core.exception.SdkException unavailable){
      // A missing or short private segment is a storage failure. Never let an
      // EOF from the backend be mistaken for a disconnected HTTP client.
      problem(response,503);
    }
  }

  private static void problem(HttpServletResponse response,int status)throws IOException{
    response.setStatus(status);
    response.setContentType("application/problem+json");
    response.getOutputStream().write(JsonMapper.builder().build().writeValueAsBytes(
        Map.of("type","about:blank","title",org.springframework.http.HttpStatus.valueOf(status).getReasonPhrase(),
            "status",status)));
  }

  private void claim(UUID owner,UUID id,long offset,UUID lease){
    files.lockCurrent(owner);
    if(db.update("""
        UPDATE public.file_uploads SET lease=?,lease_until=clock_timestamp()+interval '15 minutes'
        WHERE id=? AND owner_id=? AND received=? AND (lease IS NULL OR lease_until<=clock_timestamp())
        """,lease,id,owner,offset)!=1)throw new DavException(409,null);
    active(owner,id);
  }

  private void forget(UUID id){
    db.update("""
        UPDATE public.file_objects SET deadline=now() WHERE id IN
            (SELECT object_id FROM public.file_segments WHERE upload_id=?)
        """,id);
    db.update("DELETE FROM public.file_uploads WHERE id=?",id);
    files.abandon(id);
  }

  private UUID stage(UUID owner,Upload upload,UUID lease){
    return tx.execute(status->{
      claim(owner,upload.ticket().object(),upload.offset(),lease);
      var object=UUID.randomUUID();
      db.update("""
          INSERT INTO public.file_objects(id,owner_id,bytes,state,deadline) VALUES (?, ?, 0, 'STAGING', ?)
          """,object,owner,java.sql.Timestamp.from(upload.expiry()));
      files.protectStage(object);
      return object;
    });
  }

  void failed(UUID id,UUID key,UUID lease){
    tx.executeWithoutResult(status->{
      // A connection can fail after PostgreSQL commits the new offset. Wait
      // for any in-flight commit on this upload, then check its durable segment
      // in a new statement before reclaiming the immutable key.
      db.queryForList("SELECT id FROM public.file_uploads WHERE id=? FOR UPDATE",UUID.class,id);
      if(!db.queryForObject("SELECT EXISTS(SELECT FROM public.file_segments WHERE object_id=?)",
          Boolean.class,key))files.abandon(key);
      db.update("UPDATE public.file_uploads SET lease=NULL,lease_until=NULL WHERE id=? AND lease=?",id,lease);
    });
  }

  private long append(UUID owner,Upload upload,HttpServletRequest r)throws IOException{
    long available=upload.size()-upload.offset();
    var id=upload.ticket().object();
    var lease=UUID.randomUUID();
    var key=stage(owner,upload,lease);
    try{
      var input=new FilterInputStream(r.getInputStream()){
        long count;
        @Override public int read(byte[] data,int pos,int size)throws IOException{
          int n=super.read(data,pos,size);
          if(n>0&&(count+=n)>available)throw new DavException(413,null);
          return n;
        }
        @Override public int read()throws IOException{
          byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;
        }
      };
      var bytes=files.writeStage(owner,key,input,r.getContentLengthLong());
      return tx.execute(status->{
        files.lockCurrent(owner);
        active(owner,id);
        long offset=upload.offset()+bytes.bytes();
        if(db.update("""
            UPDATE public.file_uploads SET received=?,lease=NULL,lease_until=NULL
            WHERE id=? AND owner_id=? AND lease=? AND received=?
            """,offset,id,owner,lease,upload.offset())!=1)throw new DavException(409,null);
        if(bytes.bytes()==0)files.abandon(key);
        else db.update("""
            INSERT INTO public.file_segments(upload_id,start_at,length,checksum,object_id) VALUES (?,?,?,?,?)
            """,id,upload.offset(),bytes.bytes(),bytes.checksum(),key);
        return offset;
      });
    }catch(IOException|RuntimeException error){failed(id,key,lease);throw error;}
  }

  private FileTree.Publication publish(UUID owner,UUID id,HttpServletRequest request)throws IOException{
    var upload=active(owner,id);
    if(upload.size()!=upload.offset())throw new DavException(409,null);
    var path=files.path(upload.target());
    var lease=UUID.randomUUID();
    var key=stage(owner,upload,lease);
    try(var stream=new Segments(id,upload.size())){
      var stored=files.writeFinal(owner,key,stream,upload.size());
      return tx.execute(status->{
        files.lockCurrent(owner);
        active(owner,id);
        if(db.queryForList("SELECT id FROM public.file_uploads WHERE id=? AND lease=? FOR UPDATE",
            UUID.class,id,lease).isEmpty())throw new DavException(409,null);
        // Move the reservation to the final object within the publication transaction.
        if(db.update("UPDATE public.file_objects SET bytes=0 WHERE id=? AND state='STAGING'",id)!=1 ||
            db.update("UPDATE public.file_objects SET bytes=? WHERE id=? AND state='STAGING'",
                stored.bytes(),key)!=1)throw new DavException(409,null);
        var prior=upload.ticket();
        var ticket=new FileTree.Ticket(key,prior.parent(),prior.node(),prior.version());
        var publication=files.publish(owner,path,request,ticket,stored);
        forget(id);
        return publication;
      });
    }catch(IOException|RuntimeException error){failed(id,key,lease);throw error;}
  }

  // Open one durable segment at a time. Never retain a database cursor while streaming.
  private final class Segments extends InputStream {
    private final UUID id;
    private final long total;
    private long position,remaining;
    private Segment segment;
    private InputStream input;
    private MessageDigest hash;

    Segments(UUID id,long total){this.id=id;this.total=total;}

    @Override public int read()throws IOException{
      byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;
    }

    @Override public int read(byte[] data,int pos,int size)throws IOException{
      if(size==0)return 0;
      if(position==total)return -1;
      if(input==null){
        var segments=db.query("""
            SELECT object_id,length,checksum FROM public.file_segments WHERE upload_id=? AND start_at=?
            """,(rs,n)->new Segment(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3)),id,position);
        if(segments.size()!=1)throw new EOFException("Incomplete segment list");
        segment=segments.getFirst();
        remaining=segment.length();hash=LocalBlobs.checksum();input=blobs.open(segment.key());
      }
      int count=input.read(data,pos,(int)Math.min(remaining,size));
      if(count<0)throw new EOFException("Incomplete upload segment");
      position+=count;remaining-=count;
      hash.update(data,pos,count);
      if(remaining==0){
        if(input.read()!=-1||!HexFormat.of().formatHex(hash.digest()).equals(segment.checksum()))
          throw new IOException("Incorrect upload segment");
        input.close();input=null;
      }
      return count;
    }

    @Override public void close()throws IOException{if(input!=null)input.close();}
  }
}
