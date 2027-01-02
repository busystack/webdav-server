package org.busystack.webdav;

import static org.busystack.dav.protocol.DavXml.*;

import jakarta.servlet.http.HttpServletRequest;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.config.DeploymentProperties;
import org.busystack.dav.http.*;
import org.busystack.dav.identity.PrincipalDirectory;
import org.busystack.dav.protocol.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class FileTree {
  record Node(UUID id,UUID parent,String name,boolean folder,long revision,UUID version,
              UUID blob,long length,String type,Instant modified,Instant created,byte[] dead) {
    String etag(){return version==null?null:"\""+version+"\"";}
  }
  // Preserve a descendant's own URL and error through the transaction rollback.
  static final class MemberFailure extends RuntimeException {
    final String href;
    final DavException failure;
    MemberFailure(String href,DavException failure){
      super(failure);
      this.href=href;
      this.failure=failure;
    }
  }
  record Target(Node parent,Node node,String name){}
  record Ticket(UUID object, UUID parent,UUID node,UUID version){}
  record Publication(boolean created,String tag){}
  record Quota(long used,long reserved,long maximum){}
  record Lock(UUID token,UUID root,UUID holder,boolean shared,boolean recursive,Instant expires,byte[] owner) {
    String uri(){return "urn:uuid:"+token;}
  }

  private static final String SELECT="""
      SELECT n.*,GREATEST(v.created_at,n.mapped_at) AS created_at,v.media_type,v.object_id,b.bytes
      FROM public.file_nodes n LEFT JOIN public.file_versions v ON v.id=n.current_version
      LEFT JOIN public.file_objects b ON b.id=v.object_id WHERE n.deleted_at IS NULL AND
      """;
  private final FileAccess access;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final DeploymentProperties deployment;
  private final AccountService accounts;
  private final BlobStore blobs;
  private final UploadPolicy policy;
  private final long initialQuota;
  private final org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector introspector;

  FileTree(FileAccess access,JdbcTemplate db,TransactionTemplate tx,DeploymentProperties deployment,
      org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector introspector,
      AccountService accounts,BlobStore blobs,UploadPolicy policy,@Value("${busystack.quota-bytes:68719476736}") long quota){
    this.policy=policy;
    this.access=access;this.db=db;this.tx=tx;this.deployment=deployment;this.accounts=accounts;this.blobs=blobs;
    this.initialQuota=quota;
    this.introspector=introspector;
  }

  PrincipalDirectory directory(UUID owner) {
    return access.directory(owner);
  }

  // Directory visibility depends on both grants and group membership. The
  // principal routes do not take a tree lock, so use a single database view
  // through the last expansion. Start it after consuming the bounded body.
  @org.springframework.transaction.annotation.Transactional(
      isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  PrincipalDirectory.Result principalRead(UUID actor,
      java.util.function.Function<PrincipalDirectory,PrincipalDirectory.Result> render){
    requireCurrent(actor);
    return render.apply(directory(actor));
  }

  String rawPath(String href) {
    return DavUris.rawPath(href,deployment.publicBaseUrl());
  }

  Node reference(UUID owner,List<String> parts) {
    var roots=access.anchor()==null?db.query(SELECT+" n.owner_id=? AND n.parent_id IS NULL",this::row,owner):
        db.query(SELECT+" n.owner_id=? AND n.id=?",this::row,owner,access.anchor());
    if(roots.isEmpty())throw new DavException(404,null);
    return existing(roots.getFirst(),parts).node();
  }

  String href(List<String> path,boolean folder) {
    return access.base()+String.join("/",path.stream().map(DavUris::encode).toList())+
        (folder&&!path.isEmpty()?"/":"");
  }

  List<String> path(String href) {
    String raw=DavUris.rawPath(href,deployment.publicBaseUrl());
    String mount=URI.create(access.base()).getRawPath();
    if (raw.equals(mount)||raw.equals(mount.substring(0,mount.length()-1)))return List.of();
    if(!raw.startsWith(mount))throw new DavException(403,null);
    if(raw.length()>8192)throw new DavException(414,null);
    raw=raw.substring(mount.length());
    if(raw.endsWith("/"))raw=raw.substring(0,raw.length()-1);
    var parts=Arrays.stream(raw.split("/",-1)).map(DavUris::decode).toList();
    if(parts.size()>128||parts.stream().anyMatch(x->x.isBlank()||x.getBytes(StandardCharsets.UTF_8).length>255))
      throw new DavException(414,null);
    return parts;
  }

  private Node row(ResultSet rs,int index)throws SQLException {
    var born=rs.getTimestamp("born_at");
    var modified=rs.getTimestamp("created_at");
    return new Node(rs.getObject("id",UUID.class),rs.getObject("parent_id",UUID.class),
        rs.getString("name"),rs.getBoolean("folder"),rs.getLong("revision"),
        rs.getObject("current_version",UUID.class),rs.getObject("object_id",UUID.class),
        rs.getLong("bytes"),rs.getString("media_type"),modified==null?null:modified.toInstant(),
        born==null?null:born.toInstant(),rs.getBytes("dead"));
  }

  void requireCurrent(UUID owner) {
    var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
    // Basic and Digest authenticate a credential, not a fresh upstream login.
    // A writable mount charges the owner, but the writer is a different account.
    UUID actor=access.user(owner);
    if(!accounts.isClientAccessCurrent(owner)
        || !actor.equals(owner) && !accounts.isClientAccessCurrent(actor)
        || !org.busystack.dav.security.CurrentClient.current(auth,actor,db,introspector))
      throw new DavException(403,null);
  }

  void lockCurrent(UUID user) {
    // Take both account locks in a fixed order, including for reciprocal shares.
    // The body stream runs between transactions and holds neither lock.
    UUID actor=access.user(user);
    if(db.queryForList("SELECT id FROM public.accounts WHERE id IN (?,?) AND enabled ORDER BY id FOR UPDATE",
        UUID.class,user,actor).size()!=(actor.equals(user)?1:2))throw new DavException(403,null);
    requireCurrent(user);
  }

  private Node root(UUID user) {
    lockCurrent(user);
    if(access.anchor()!=null){
      access.check(user);
      return db.queryForObject(SELECT+" n.owner_id=? AND n.id=?",this::row,user,access.anchor());
    }
    db.update("INSERT INTO public.file_quota(owner_id,quota) VALUES (?,?) ON CONFLICT DO NOTHING",user,initialQuota);
    db.update("INSERT INTO public.file_nodes(owner_id,name,folder) VALUES (?,'',true) ON CONFLICT DO NOTHING",user);
    return db.queryForObject(SELECT+" n.owner_id=? AND n.parent_id IS NULL",this::row,user);
  }

  private Target lookup(Node root,List<String> path) {
    Node parent=null,current=root;
    for(String segment:path){
      if(current==null||!current.folder())throw new DavException(409,null);
      parent=current;
      var found=db.query(SELECT+" n.parent_id=? AND n.name=?",this::row,parent.id(),segment);
      current=found.isEmpty()?null:found.getFirst();
    }
    return new Target(parent,current,path.isEmpty()?"":path.getLast());
  }

  private Target existing(Node root,List<String> path) {
    try{
      var target=lookup(root,path);
      if(target.node()!=null)return target;
    }catch(DavException missing){
      if(missing.status()!=409)throw missing;
    }
    throw new DavException(404,null);
  }

  Quota quota(UUID owner) {
    return db.queryForObject("SELECT used,reserved,quota FROM public.file_quota WHERE owner_id=?",
        (rs,row)->new Quota(rs.getLong(1),rs.getLong(2),rs.getLong(3)),owner);
  }

  List<Node> childrenOf(Node node) {
    var data=db.query(SELECT+" n.parent_id=? ORDER BY n.name LIMIT 2001",this::row,node.id());
    if(data.size()>2000)throw new DavException(507,d("number-of-matches-within-limits"));
    return data;
  }

  List<Lock> locks(Node node) {
    if(node==null)return List.of();
    return db.query("""
        WITH RECURSIVE ancestors AS (
          SELECT id,parent_id FROM public.file_nodes WHERE id=?
          UNION ALL SELECT n.id,n.parent_id FROM public.file_nodes n JOIN ancestors a ON a.parent_id=n.id
        )
        SELECT l.* FROM public.file_locks l JOIN ancestors a ON l.root_id=a.id
        WHERE l.expires_at>clock_timestamp() AND (l.recursive OR l.root_id=?)
        """,(rs,row)->new Lock(rs.getObject("token",UUID.class),rs.getObject("root_id",UUID.class),
          rs.getObject("holder",UUID.class),rs.getBoolean("shared"),rs.getBoolean("recursive"),rs.getTimestamp("expires_at").toInstant(),
          rs.getBytes("owner_xml")),node.id(),node.id());
  }

  private Set<String> evaluate(Node root,List<String> path,HttpServletRequest r,Node node,boolean mutation) {
    return evaluate(root,path,r,node,mutation,false);
  }

  private Set<String> evaluate(Node root,List<String> path,HttpServletRequest r,Node node,
      boolean mutation,boolean refresh){
    var inputs=Collections.list(r.getHeaders("If"));
    Set<String> tokens=Set.of();
    if(!inputs.isEmpty()){
      if(inputs.size()!=1)throw new DavException(400,null);
      var condition=DavIf.parse(inputs.getFirst(),href(path,node!=null&&node.folder()),this::path);
      if(!condition.matchesStates(target->{
        Node item;
        try{item=lookup(root,target).node();}
        catch(DavException missing){
          if(missing.status()!=409)throw missing;
          return DavIf.ResourceState.ABSENT;
        }
        if(item==null)return DavIf.ResourceState.ABSENT;
        var states=new HashSet<String>();
        locks(item).forEach(lock->states.add(lock.uri()));
        if(item.folder())states.add(checkpoint(item.id(),item.revision()));
        return new DavIf.ResourceState(item.etag(),states);
      }))throw new DavException(412,refresh?d("lock-token-matches-request-uri"):null);
      tokens=condition.submittedTokens();
    }
    if(mutation)HttpConditions.write(r).check(node==null?null:node.etag(),node!=null,node==null?null:node.modified());
    return tokens;
  }

  private UUID client() {
    return UUID.fromString(org.springframework.security.core.context.SecurityContextHolder.getContext()
        .getAuthentication().getName());
  }

  private void requireTokens(Node node,Set<String> tokens) {
    var active=locks(node);
    if(!active.isEmpty()&&active.stream().noneMatch(lock->tokens.contains(lock.uri())&&lock.holder().equals(client())))
      throw new DavException(423,d("lock-token-submitted"),rootHref(node.id()),null);
  }

  private void checkPublication(Node root,Target target,List<String> path,HttpServletRequest r) {
    if(target.node()!=null&&target.node().folder())throw new DavException(405,null);
    if(target.parent()==null||r.getRequestURI().endsWith("/"))throw new DavException(409,null);
    checkPath(path,false);
    var tokens=evaluate(root,path,r,target.node(),true);
    requireTokens(target.node()==null?target.parent():target.node(),tokens);
  }

  private void reserve(UUID owner,long length) {
    if(length<0||db.update("""
        UPDATE public.file_quota SET reserved=reserved+? WHERE owner_id=? AND ?<=quota-used-reserved
        """,length,owner,length)!=1)throw new DavException(507,d("quota-not-exceeded"));
  }

  Ticket prepare(UUID owner,List<String> path,HttpServletRequest r,long length,boolean writeNow){
    Node root=root(owner);
    Target target=lookup(root,path);
    checkPublication(root,target,path,r);
    policy.admit(target.name(),length,"PUT".equals(r.getMethod())?r.getContentType():null);
    reserve(owner,length);
    UUID key=UUID.randomUUID();
    db.update("INSERT INTO public.file_objects(id,owner_id,bytes,state,deadline) VALUES (?,?,?,'STAGING',now()+interval '1 day')",
        key,owner,length);
    if(writeNow)protectStage(key);
    return new Ticket(key,target.parent().id(),target.node()==null?null:target.node().id(),
        target.node()==null?null:target.node().version());
  }

  Publication put(UUID owner,List<String> path,HttpServletRequest r)throws IOException {
    if(r.getHeader("Content-Range")!=null||Collections.list(r.getHeaders("Content-Type")).size()>1)
      throw new DavException(400,null);
    long length=r.getContentLengthLong();
    Ticket ticket=tx.execute(t->prepare(owner,path,r,Math.max(0,length),true));
    try{
      InputStream stream=r.getInputStream();
      if(length<0)stream=new FilterInputStream(stream){
        long received;
        @Override public int read(byte[] buf,int offset,int amount)throws IOException{
          int n=super.read(buf,offset,amount);
          if(n>0)policy.size(received+=n);
          if(n>0)tx.executeWithoutResult(status->{
            reserve(owner,n);
            if(db.update("UPDATE public.file_objects SET bytes=bytes+? WHERE id=? AND state='STAGING'",
                n,ticket.object())!=1)throw new DavException(409,null);
          });
          return n;
        }
        @Override public int read()throws IOException{
          var one=new byte[1];
          return read(one,0,1)<0?-1:one[0]&255;
        }
      };
      var stored=writeFinal(owner,ticket.object(),stream,length);
      return tx.execute(status->publish(owner,path,r,ticket,stored));
    }catch(IOException|RuntimeException failure){
      tx.executeWithoutResult(status->abandon(ticket.object()));
      throw failure;
    }
  }

  Publication publish(UUID owner,List<String> path,HttpServletRequest r,Ticket ticket,BlobStore.Stored stored){
    var root=root(owner);
    Target target=lookup(root,path);
    checkPublication(root,target,path,r);
    policy.admit(target.name(),stored.bytes(),"PUT".equals(r.getMethod())?r.getContentType():null);
    if(!ticket.parent().equals(target.parent().id())
        ||!Objects.equals(ticket.node(),target.node()==null?null:target.node().id())
        ||!Objects.equals(ticket.version(),target.node()==null?null:target.node().version()))
      // An unconditional DAV request cannot receive 412 (RFC 4918 §12.1).
      // The separate publish API has its own stored target precondition.
      throw new DavException("POST".equals(r.getMethod())?412:409,null);
    if(db.update("""
        UPDATE public.file_objects SET state='PUBLISHED',checksum=?,deadline=NULL
        WHERE id=? AND owner_id=? AND bytes=? AND state='STAGING' AND deadline>clock_timestamp()
          AND (NOT ? OR verified_text)
        """,stored.checksum(),ticket.object(),owner,stored.bytes(),policy.textOnly())!=1)throw new DavException(409,null);
    db.update("UPDATE public.file_quota SET reserved=reserved-?,used=used+? WHERE owner_id=?",
        stored.bytes(),stored.bytes(),owner);
    String media="PUT".equals(r.getMethod())?r.getContentType():"application/octet-stream";
    if(media==null||media.length()>255||media.chars().anyMatch(Character::isISOControl))media="application/octet-stream";
    return commitRevision(owner,target,ticket.object(),policy.textOnly()?UploadPolicy.TEXT:media);
  }

  private Publication commitRevision(UUID owner,Target target,UUID object,String media){
    UUID id=target.node()==null?create(owner,target,false):target.node().id();
    var version=db.queryForObject("INSERT INTO public.file_versions(owner_id,node_id,object_id,media_type) VALUES (?,?,?,?) RETURNING id",
        UUID.class,owner,id,object,media);
    db.update("UPDATE public.file_nodes SET current_version=? WHERE id=?",version,id);
    change(target.parent(),target.name(),id,version);
    return new Publication(target.node()==null,"\""+version+"\"");
  }

  private UUID create(UUID owner,Target target,boolean folder) {
    return db.queryForObject("INSERT INTO public.file_nodes(owner_id,parent_id,name,folder) VALUES (?,?,?,?) RETURNING id",
        UUID.class,owner,target.parent().id(),target.name(),folder);
  }

  private void change(Node parent,String name,UUID node,UUID version) {
    var revision=db.queryForObject("UPDATE public.file_nodes SET revision=revision+1 WHERE id=? RETURNING revision",
        Long.class,parent.id());
    db.update("""
        INSERT INTO public.file_changes(parent_id,revision,name,node_id,version_id,dead,folder_revision,mapped_at)
        VALUES (?,?,?,?,?,(SELECT dead FROM public.file_nodes WHERE id=?),
            (SELECT revision FROM public.file_nodes WHERE id=? AND folder),
            (SELECT mapped_at FROM public.file_nodes WHERE id=?))
        """,parent.id(),revision,name,node,version,node,node,node);
  }

  void abandon(UUID key) {
    db.update("""
        WITH abandoned AS (
          UPDATE public.file_objects SET state='CLEANUP',deadline=now()
          WHERE id=? AND state='STAGING' RETURNING owner_id,bytes
        )
        UPDATE public.file_quota q SET reserved=reserved-a.bytes FROM abandoned a WHERE a.owner_id=q.owner_id
        """,key);
  }

  @Scheduled(fixedDelay=60000)
  public void cleanup() {
    db.update("DELETE FROM public.file_pages WHERE expires_at<=now()");
    db.update("DELETE FROM public.file_shared_tokens WHERE expires_at<=now()");
    db.update("DELETE FROM public.file_downloads WHERE expires_at<=now()");
    for(UUID key:db.queryForList("""
        SELECT id FROM public.file_objects o WHERE deadline<=now()
        AND NOT EXISTS(SELECT 1 FROM public.file_downloads d WHERE d.object_id=o.id)
        ORDER BY deadline LIMIT 50
        """,UUID.class)){
      try {
        tx.executeWithoutResult(status->abandon(key));
        // Compare the row version across slow storage I/O. A very late writer
        // can have requeued this key after a stale cleanup removed the object.
        var marker=db.queryForList("SELECT xmin::text FROM public.file_objects WHERE id=? AND state='CLEANUP'",
            String.class,key);
        if(marker.isEmpty())continue;
        blobs.remove(key);
        // The first delete may race a delayed provider operation. Record a
        // second pass atomically with retiring this precise cleanup generation.
        db.update("""
            WITH retired AS (
              DELETE FROM public.file_objects WHERE id=? AND state='CLEANUP' AND xmin::text=? RETURNING id
            )
            INSERT INTO public.file_retired_keys(id,recheck_at)
              SELECT id,clock_timestamp()+interval '48 hours' FROM retired
            ON CONFLICT (id) DO UPDATE SET recheck_at=EXCLUDED.recheck_at
            """,key,marker.getFirst());
      } catch(IOException|RuntimeException unavailable) {
        org.slf4j.LoggerFactory.getLogger(FileTree.class).warn("Pending staging cleanup will retry");
      }
    }
    for(UUID key:db.queryForList("""
        SELECT id FROM public.file_retired_keys WHERE recheck_at<=now() ORDER BY recheck_at LIMIT 100
        """,UUID.class)){
      try {
        tx.executeWithoutResult(status->recheckRetiredKey(key));
      } catch(RuntimeException unavailable) {
        // A lost COMMIT response is safe. Back off only an outstanding, due
        // marker. An independently renewed marker must keep its full window.
        db.update("""
            UPDATE public.file_retired_keys SET recheck_at=now()+interval '15 minutes'
            WHERE id=? AND recheck_at<=now()
            """,key);
        org.slf4j.LoggerFactory.getLogger(FileTree.class).warn("Retired object cleanup will retry");
      }
    }
  }

  private void recheckRetiredKey(UUID key){
    // Serialize one retired UUID only. No account, tree or quota lock is held
    // across storage I/O. A second process skips an in-flight recheck.
    if(db.queryForList("""
        SELECT id FROM public.file_retired_keys WHERE id=? AND recheck_at<=now() FOR UPDATE SKIP LOCKED
        """,UUID.class,key).isEmpty())return;
    // A registration protects every version, trash item, active upload and
    // download. Check in a fresh snapshot after obtaining the retirement lock.
    if(!db.queryForObject("""
        SELECT EXISTS(SELECT FROM public.file_objects WHERE id=?)
            OR EXISTS(SELECT FROM public.file_segments WHERE object_id=?)
        """,Boolean.class,key,key)){
      try{blobs.remove(key);}
      catch(IOException unavailable){throw new UncheckedIOException(unavailable);}
    }
    db.update("DELETE FROM public.file_retired_keys WHERE id=?",key);
  }

  // A stream pins its immutable key across processes. Reuse the download lease
  // table so both readers and writers block physical removal and renew the same
  // way. Install this pin in the transaction that creates the staging row.
  void protectStage(UUID key) {
    db.update("INSERT INTO public.file_downloads(id,object_id) VALUES (?,?)",key,key);
  }

  BlobStore.Stored writeStage(UUID owner,UUID key,InputStream input,long length)throws IOException{
    return writeStage(owner,key,input,length,false);
  }

  BlobStore.Stored writeFinal(UUID owner,UUID key,InputStream input,long length)throws IOException{
    policy.size(length);
    return writeStage(owner,key,input,length,true);
  }

  private BlobStore.Stored writeStage(UUID owner,UUID key,InputStream input,long length,boolean complete)throws IOException{
    liveStreams.add(key);
    boolean lost;
    BlobStore.Stored stored;
    try{
      stored=blobs.write(key,input,length);
      if(complete&&policy.textOnly()){
        policy.verify(blobs,key,stored);
        if(db.update("UPDATE public.file_objects SET verified_text=true WHERE id=? AND owner_id=? AND state='STAGING'",
            key,owner)!=1)throw new DavException(409,null);
      }
    }finally{
      liveStreams.remove(key);
      // A process paused beyond the renewal window can resume after cleanup.
      // If its pin was lost, leave a durable retry even for a late S3 completion.
      lost=db.update("DELETE FROM public.file_downloads WHERE id=? AND object_id=?",key,key)!=1;
      if(lost){
        db.update("""
            INSERT INTO public.file_objects(id,owner_id,bytes,state,deadline)
            VALUES (?,?,0,'CLEANUP',now()) ON CONFLICT (id) DO UPDATE SET deadline=clock_timestamp()
            WHERE file_objects.state='CLEANUP'
            """,key,owner);
      }
    }
    if(lost)throw new DavException(409,null);
    return stored;
  }

  record Download(Node node,UUID lease){}
  private final Set<UUID> liveStreams = java.util.concurrent.ConcurrentHashMap.newKeySet();

  // Refresh only this process's active streams. A crashed worker cannot renew
  // its leases, and another worker never extends them accidentally.
  @Scheduled(fixedDelay=300000)
  void renewDownloads() {
    var leases = List.copyOf(liveStreams);
    if (!leases.isEmpty()) db.batchUpdate("""
        UPDATE public.file_downloads SET expires_at=clock_timestamp()+interval '24 hours'
        WHERE id=? AND expires_at>clock_timestamp()
        """, leases, 100, (stmt, lease) -> stmt.setObject(1,lease));
  }

  // Walks, restores and aliases must validate the destination name even when
  // the same immutable key was already verified for another binding.
  private void checkStored(String name,UUID key,String media){
    if(!policy.textOnly())return;
    policy.name(name);
    if(!UploadPolicy.TEXT.equals(media)||!db.queryForObject("""
        SELECT EXISTS(SELECT FROM public.file_objects WHERE id=? AND state='PUBLISHED' AND verified_text)
        """,Boolean.class,key))throw new DavException(403,null);
  }

  Download download(UUID owner,List<String> path,HttpServletRequest request){
    var active = inspect(owner,path,request,node->{
      if(node.folder())throw new DavException(405,null);
      checkStored(node.name(),node.blob(),node.type());
      UUID lease=db.queryForObject("INSERT INTO public.file_downloads(object_id) VALUES (?) RETURNING id",
          UUID.class,node.blob());
      return new Download(node,lease);
    });
    liveStreams.add(active.lease());
    return active;
  }

  void finished(Download download){
    liveStreams.remove(download.lease());
    db.update("DELETE FROM public.file_downloads WHERE id=?",download.lease());
  }

  record Capabilities(List<String> methods,boolean collection){}
  Capabilities capabilities(UUID owner,List<String> path,HttpServletRequest request) {
    return tx.execute(status->{
      var root=root(owner);
      Node current;
      try{current=lookup(root,path).node();}
      catch(DavException missing){
        if(missing.status()!=409)throw missing;
        if(request!=null)throw new DavException(404,null);
        return new Capabilities(List.of("OPTIONS"),false);
      }
      if(request!=null)evaluate(root,path,request,current,true);
      if(current==null)return new Capabilities(List.of("OPTIONS","PUT","MKCOL","LOCK"),false);
      return new Capabilities(FileProperties.methods(current.folder(),path.isEmpty(),access.anchor()!=null),current.folder());
    });
  }

  <T> T inspect(UUID owner,List<String> path,HttpServletRequest r,java.util.function.Function<Node,T> read) {
    return tx.execute(status->{
      var root=root(owner);var item=existing(root,path).node();
      evaluate(root,path,r,item,!Set.of("GET","HEAD").contains(r.getMethod()));
      return read.apply(item);
    });
  }

  void acl(UUID owner,List<String> path,HttpServletRequest request,org.w3c.dom.Element acl) {
    tx.executeWithoutResult(status->{
      var root=root(owner);var node=existing(root,path).node();
      if(!node.folder())throw new DavException(405,null);
      requireTokens(node,evaluate(root,path,request,node,true));
      access.replace(owner,node,acl);
    });
  }

  // DAV:displayname is #PCDATA. Extension elements are allowed in
  // structural commands but never in this live value (§§15.2, 17).
  private static String displayLabel(byte[] data){
    if(data==null)return null;
    var value=parse(data);
    if(!children(value).isEmpty())throw new DavException(400,null);
    return scalarText(value);
  }

  byte[] patch(UUID owner,List<String> path,HttpServletRequest r,PropertyUpdate updates){
    return tx.execute(status->{
      var root=root(owner);var target=existing(root,path);
      var node=target.node();
      requireTokens(node,evaluate(root,path,r,node,true));
      if(updates.accepted()){
        for(var edit:updates.edits())if(edit.name().equals(d("displayname")))displayLabel(edit.xml());
        var values=updates.apply(PropertyUpdate.decode(node.dead()));
        var encoded=PropertyUpdate.encode(values);
        String label=displayLabel(values.get(d("displayname")));
        db.update("UPDATE public.file_nodes SET dead=?,label=? WHERE id=?",encoded,label,node.id());
        if(target.parent()!=null)change(target.parent(),target.name(),node.id(),node.version());
      }
      return updates.response(href(path,node.folder()));
    });
  }

  void createFolder(UUID owner,List<String> path,HttpServletRequest r,Map<javax.xml.namespace.QName,byte[]> properties) {
    tx.executeWithoutResult(status->{
      var root=root(owner);var target=lookup(root,path);
      var tokens=evaluate(root,path,r,target.node(),true);
      if(target.node()!=null)throw new DavException(405,d("resource-must-be-null"));
      requireTokens(target.parent(),tokens);
      checkPath(path,true);
      var id=create(owner,target,true);
      if(!properties.isEmpty()){
        var label=properties.get(d("displayname"));
        db.update("UPDATE public.file_nodes SET dead=?,label=? WHERE id=?",
            PropertyUpdate.encode(properties),displayLabel(label),id);
      }
      change(target.parent(),target.name(),id,null);
    });
  }

  void delete(UUID owner,List<String> path,HttpServletRequest r){
    tx.executeWithoutResult(status->{
      var root=root(owner);var target=existing(root,path);
      var node=target.node();
      if(target.parent()==null)throw new DavException(403,null);
      if(node.folder()&&r.getHeader("Depth")!=null
          &&(Collections.list(r.getHeaders("Depth")).size()!=1||!"infinity".equalsIgnoreCase(r.getHeader("Depth"))))throw new DavException(400,null);
      var tokens=evaluate(root,path,r,node,true);
      remove(target,tokens);
    });
  }

  private void requireTreeTokens(Target target,Set<String> tokens){
      var node=target.node();
      requireTokens(node,tokens);
      requireTokens(target.parent(),tokens);
      if(node.folder()){
        var active=db.queryForList("""
            WITH RECURSIVE subtree(id) AS (
              SELECT id FROM public.file_nodes WHERE parent_id=? AND deleted_at IS NULL
              UNION ALL SELECT n.id FROM public.file_nodes n JOIN subtree s ON n.parent_id=s.id WHERE n.deleted_at IS NULL
            )
            SELECT DISTINCT l.root_id FROM public.file_locks l JOIN subtree s ON s.id=l.root_id
            WHERE l.expires_at>clock_timestamp() ORDER BY l.root_id
            """,UUID.class,node.id());
        for(var id:active){
          try{requireTokens(db.queryForObject(SELECT+" n.id=?",this::row,id),tokens);}
          catch(DavException failure){throw new MemberFailure(rootHref(id),failure);}
        }
      }
  }

  private void releaseTreeLocks(Node node){
      db.update("""
          WITH RECURSIVE subtree(id) AS (
            SELECT id FROM public.file_nodes WHERE id=?
            UNION ALL SELECT n.id FROM public.file_nodes n JOIN subtree s ON n.parent_id=s.id
          ) DELETE FROM public.file_locks WHERE root_id IN (SELECT id FROM subtree)
          """,node.id());
  }

  private void remove(Target target,Set<String> tokens){
    var node=target.node();
    requireTreeTokens(target,tokens);
    if(node.folder())access.unshareTree(node.id());
    db.update("UPDATE public.file_nodes SET deleted_at=clock_timestamp() WHERE id=?",node.id());
    releaseTreeLocks(node);
    change(target.parent(),target.name(),null,null);
  }

  private boolean prefix(List<String> a,List<String> b){
    return a.size()<=b.size()&&a.equals(b.subList(0,a.size()));
  }

  boolean transfer(UUID owner,List<String> source,HttpServletRequest r){
    boolean move="MOVE".equals(r.getMethod());
    if(Collections.list(r.getHeaders("Destination")).size()!=1
        ||Collections.list(r.getHeaders("Overwrite")).size()>1)throw new DavException(400,null);
    final List<String> dest;
    try{dest=path(r.getHeader("Destination"));}
    catch(DavException invalid){
      if(invalid.status()==414)throw new DavException(400,null);
      throw invalid;
    }
    String depth=r.getHeader("Depth"),overwrite=r.getHeader("Overwrite");
    if(overwrite!=null&&!"T".equalsIgnoreCase(overwrite)&&!"F".equalsIgnoreCase(overwrite))
      throw new DavException(400,null);
    if(prefix(source,dest)||prefix(dest,source))throw new DavException(403,null);
    return tx.execute(status->{
      var root=root(owner);
      var from=existing(root,source);
      var node=from.node();
      if(node.folder()&&depth!=null&&(Collections.list(r.getHeaders("Depth")).size()>1
          ||!"infinity".equalsIgnoreCase(depth)&&!(depth.equals("0")&&!move)))throw new DavException(400,null);
      var target=lookup(root,dest);
      // A slash can identify an existing collection being replaced by a file.
      if(!node.folder() && r.getHeader("Destination").endsWith("/") && target.node()==null)
        throw new DavException(409,null);
      var tokens=evaluate(root,source,r,node,true);
      if(target.node()!=null&&"F".equalsIgnoreCase(overwrite))throw new DavException(412,null);
      if(node.folder()&&!"0".equals(depth)){
        var condition=HttpConditions.write(r);
        if(!condition.equals(WriteCondition.none()))checkDescendantConditions(node,source,condition);
      }
      requireTokens(target.parent(),tokens);
      if(move)requireTreeTokens(from,tokens);
      if(target.node()!=null)remove(target,tokens);
      if(move){
        verifyDepth(node,dest,true);
        releaseTreeLocks(node);
        db.update("UPDATE public.file_nodes SET parent_id=?,name=? WHERE id=?",
            target.parent().id(),target.name(),node.id());
        remap(node);
        change(from.parent(),from.name(),null,null);
        change(target.parent(),target.name(),node.id(),node.version());
      }else{
        copy(owner,node,target,!"0".equals(depth),dest);
      }
      return target.node()==null;
    });
  }

  // RFC 4918 §§9.8.3 and 9.9.2 extend HTTP validators to each source
  // member. The DAV If header still has one OR over all lists (§10.4.3),
  // with tags naming their own resources. Check locks separately below.
  private void checkDescendantConditions(Node node,List<String> path,WriteCondition condition){
    for(var child:childrenOf(node)){
      var nested=new ArrayList<>(path);
      nested.add(child.name());
      try{
        condition.check(child.etag(),true,child.modified());
        if(child.folder())checkDescendantConditions(child,nested,condition);
      }catch(DavException failure){
        throw new MemberFailure(href(nested,child.folder()),failure);
      }
    }
  }

  // RFC 4918 §8.8 defines Last-Modified per URL. A file moved over a newer
  // destination must not inherit an older validator. Retain immutable version
  // dates, and make each changed child's new mapping visible to sync readers.
  private void remap(Node node){
    if(node.folder()){
      for(var child:childrenOf(node)){
        remap(child);
        if(!child.folder())change(node,child.name(),child.id(),child.version());
      }
    }else db.update("UPDATE public.file_nodes SET mapped_at=clock_timestamp() WHERE id=?",node.id());
  }

  private void verifyDepth(Node source,List<String> path,boolean transfer){
    checkPath(path,source.folder());
    if(!source.folder())checkStored(path.getLast(),source.blob(),source.type());
    if(source.folder())for(var child:childrenOf(source)){
      var nested=new ArrayList<>(path);nested.add(child.name());
      try{verifyDepth(child,nested,transfer);}
      catch(DavException failure){
        if(!transfer)throw failure;
        throw new MemberFailure(href(nested,child.folder()),failure);
      }
    }
  }

  private void checkPath(List<String> path,boolean folder){
    // These are generated destination names, not the Request-URI (§12.2).
    if(path.size()>128||URI.create(href(path,folder)).getRawPath().length()>8192)
      throw new DavException(403,null);
    if(access.anchor()!=null)access.checkOwnerPath(path,folder);
  }

  // Copying a revision adds a durable reference to one immutable published object.
  // Charge its logical length independently, even when physical bytes are shared.
  private void copy(UUID owner,Node source,Target target,boolean descend,List<String> path){
    checkPath(path,source.folder());
    if(!source.folder())checkStored(target.name(),source.blob(),source.type());
    var id=create(owner,target,source.folder());
    db.update("UPDATE public.file_nodes SET dead=?,label=(SELECT label FROM public.file_nodes WHERE id=?) WHERE id=?",
        source.dead(),source.id(),id);
    UUID version=null;
    if(!source.folder()){
      if(db.update("UPDATE public.file_quota SET used=used+? WHERE owner_id=? AND ?<=quota-used-reserved",
          source.length(),owner,source.length())!=1)throw new DavException(507,d("quota-not-exceeded"));
      version=db.queryForObject("""
          INSERT INTO public.file_versions(owner_id,node_id,object_id,media_type) VALUES (?,?,?,?) RETURNING id
          """,UUID.class,owner,id,source.blob(),source.type());
      db.update("UPDATE public.file_nodes SET current_version=? WHERE id=?",version,id);
    }else if(descend){
      var parent=db.queryForObject(SELECT+" n.id=?",this::row,id);
      for(var child:childrenOf(source)){
        var nested=new ArrayList<>(path);nested.add(child.name());
        try{copy(owner,child,new Target(parent,null,child.name()),true,nested);}
        catch(DavException failure){throw new MemberFailure(href(nested,child.folder()),failure);}
      }
    }
    change(target.parent(),target.name(),id,version);
  }

  String rootHref(UUID id){
    var parts=db.queryForList("""
        WITH RECURSIVE ancestors AS (
          SELECT id,parent_id,name,0 AS level FROM public.file_nodes WHERE id=?
          UNION ALL SELECT n.id,n.parent_id,n.name,a.level+1
            FROM public.file_nodes n JOIN ancestors a ON n.id=a.parent_id
        ) SELECT name FROM ancestors WHERE parent_id IS NOT NULL
          AND (?::uuid IS NULL OR level<(SELECT level FROM ancestors WHERE id=?)) ORDER BY level DESC
        """,String.class,id,access.anchor(),access.anchor());
    return href(parts,db.queryForObject("SELECT folder FROM public.file_nodes WHERE id=?",Boolean.class,id));
  }

  String lockHref(Lock lock){return rootHref(lock.root());}

  record DiscoveredLock(Lock lock,String href){}
  record LockResult(Lock value,boolean created,List<DiscoveredLock> discovery,int lifetime){}

  // RFC 4918 §§6.6 and 10.7. Negotiate finite leases, maximum ten minutes.
  private static int lockLifetime(HttpServletRequest request) {
    int selected=0;
    for(String field:Collections.list(request.getHeaders("Timeout"))) {
      for(String token:field.split(",",-1)) {
        String value=token.trim();
        if(value.equalsIgnoreCase("Infinite"))continue;
        if(!value.matches("(?i)Second-[0-9]+"))throw new DavException(400,null);
        long seconds=0;
        for(int i=7;i<value.length();i++){
          seconds=seconds*10+(value.charAt(i)-'0');
          if(seconds>4294967295L)throw new DavException(400,null);
        }
        if(selected==0 && seconds>=1 && seconds<=600)selected=(int)seconds;
      }
    }
    return selected>0 ? selected : 600;
  }

  LockResult lock(UUID owner,List<String> path,HttpServletRequest r,byte[] body)throws IOException{
    if(body.length==0&&r.getHeader("If")==null)throw new DavException(400,null);
    int lifetime=lockLifetime(r);
    if(body.length>0&&Collections.list(r.getHeaders("Depth")).size()>1)throw new DavException(400,null);
    var ticket=body.length==0?null:tx.execute(status->{
      var target=lookup(root(owner),path);
      return target.node()==null?prepare(owner,path,r,0,true):null;
    });
    try{
      var empty=ticket==null?null:writeFinal(owner,ticket.object(),InputStream.nullInputStream(),0);
      return tx.execute(status->{
        if(ticket!=null)publish(owner,path,r,ticket,empty);
        var lock=applyLock(owner,path,r,body,ticket!=null,lifetime);
        // RFC 4918 §9.10.2 requires the full property on refresh, including
        // unaffected shared locks. Snapshot paths under the same owner lock.
        var active=body.length==0?locks(lookup(root(owner),path).node()):List.of(lock);
        var discovery=active.stream().map(item->new DiscoveredLock(item,lockHref(item))).toList();
        return new LockResult(lock,ticket!=null,discovery,lifetime);
      });
    }catch(IOException|RuntimeException failure){
      if(ticket!=null)tx.executeWithoutResult(status->abandon(ticket.object()));
      throw failure;
    }
  }

  private Lock applyLock(UUID owner,List<String> path,HttpServletRequest r,byte[] body,boolean created,int lifetime){
      var root=root(owner);var target=lookup(root,path);var node=target.node();
      var tokens=created?Set.<String>of():evaluate(root,path,r,node,true,body.length==0);
      db.update("DELETE FROM public.file_locks WHERE expires_at<=now()");
      if(body.length==0){
        if(node==null||tokens.size()!=1)throw new DavException(412,d("lock-token-matches-request-uri"));
        // RFC 4918 §9.10.2 accepts any URI within the lock's scope.
        var lock=locks(node).stream().filter(l->tokens.contains(l.uri()))
            .findFirst().orElseThrow(()->new DavException(412,d("lock-token-matches-request-uri")));
        if(!lock.holder().equals(access.user(owner)))throw new DavException(403,null);
        if(db.update("""
            UPDATE public.file_locks SET expires_at=clock_timestamp()+make_interval(secs=>?)
            WHERE token=? AND holder=? AND expires_at>clock_timestamp()
            """,lifetime,lock.token(),access.user(owner))!=1)throw new DavException(412,d("lock-token-matches-request-uri"));
        return locks(node).stream().filter(l->l.token().equals(lock.token())).findFirst()
            .orElseThrow(()->new DavException(412,d("lock-token-matches-request-uri")));
      }
      var info=parse(body,r.getContentType());
      if(!is(info,DAV,"lockinfo"))throw new DavException(400,null);
      var type=required(info,DAV,"locktype");
      var write=required(type,DAV,"write");
      var scope=required(info,DAV,"lockscope");
      var choices=children(scope,DAV,"exclusive","shared");
      if(choices.size()!=1)throw new DavException(400,null);
      for(var command:List.of(info,type,write,scope,choices.getFirst()))
        if(!scalarText(command).isBlank())throw new DavException(400,null);
      boolean shared=is(choices.getFirst(),DAV,"shared");
      var holder=child(info,DAV,"owner");
      String depth=r.getHeader("Depth");
      if(depth!=null&&!depth.equals("0")&&!depth.equalsIgnoreCase("infinity"))throw new DavException(400,null);
      boolean recursive=!"0".equals(depth);
      if(node==null)throw new DavException(409,null);
      if(locks(node).stream().anyMatch(existing->!existing.shared()||!shared))
        throw new DavException(423,d("no-conflicting-lock"),recursive&&node.folder()?href(path,true):null,null);
      if(recursive&&node.folder()){
        var conflicts=db.queryForList("""
          WITH RECURSIVE subtree(id) AS (
            SELECT id FROM public.file_nodes WHERE parent_id=? AND deleted_at IS NULL
            UNION ALL SELECT n.id FROM public.file_nodes n JOIN subtree s ON n.parent_id=s.id WHERE n.deleted_at IS NULL
          ) SELECT l.root_id FROM public.file_locks l JOIN subtree s ON s.id=l.root_id
            WHERE l.expires_at>clock_timestamp() AND (NOT l.shared OR NOT ?) ORDER BY l.root_id LIMIT 1
          """,UUID.class,node.id(),shared);
        if(!conflicts.isEmpty())
          throw new DavException(423,d("no-conflicting-lock"),rootHref(conflicts.getFirst()),null);
      }
      var token=db.queryForObject("""
          INSERT INTO public.file_locks(root_id,holder,owner_xml,shared,recursive,expires_at)
          VALUES (?,?,?,?,?,clock_timestamp()+make_interval(secs=>?)) RETURNING token
          """,UUID.class,node.id(),access.user(owner),holder==null?null:propertyBytes(holder),shared,recursive,lifetime);
      return locks(node).stream().filter(l->l.token().equals(token)).findFirst().orElseThrow();
  }

  void unlock(UUID owner,List<String> path,HttpServletRequest r) {
    tx.executeWithoutResult(status->{
      var root=root(owner);
      var node=lookup(root,path).node();
      String header=r.getHeader("Lock-Token");
      if(Collections.list(r.getHeaders("Lock-Token")).size()!=1||!header.startsWith("<")||!header.endsWith(">"))
        throw new DavException(400,null);
      try{
        if(!URI.create(header.substring(1,header.length()-1)).isAbsolute())throw new DavException(400,null);
      }catch(IllegalArgumentException malformed){throw new DavException(400,null);}
      var lock=locks(node).stream().filter(l->header.equals("<"+l.uri()+">")).findFirst()
          .orElseThrow(()->new DavException(409,d("lock-token-matches-request-uri")));
      // The protected owner ACE includes DAV:unlock. A recipient may only
      // release their own lock, even when the mount is still writable.
      UUID actor=access.user(owner);
      if(!actor.equals(owner)&&!actor.equals(lock.holder()))
        throw DavAcl.denied(href(path,node.folder()),"unlock");
      evaluate(root,path,r,node,true);
      if(db.update("DELETE FROM public.file_locks WHERE token=? AND expires_at>clock_timestamp()",lock.token())!=1)
        throw new DavException(409,d("lock-token-matches-request-uri"));
    });
  }
  private static final String PAGE="urn:busystack:files-page:";

  private static final String CHECKPOINT="urn:busystack:files:";

  String checkpoint(UUID folder,long revision){
    // All readers and writers hold the owner's account lock. Reuse the same token
    // on retries, including the last page of a now-historical snapshot.
    var ids=db.queryForList("SELECT id FROM public.file_checkpoints WHERE folder_id=? AND revision=?",
        UUID.class,folder,revision);
    UUID id=ids.isEmpty()?db.queryForObject("""
        INSERT INTO public.file_checkpoints(owner_id,folder_id,revision)
        SELECT owner_id,id,? FROM public.file_nodes WHERE id=?
        ON CONFLICT(folder_id,revision) DO UPDATE SET revision=EXCLUDED.revision RETURNING id
        """,UUID.class,revision,folder):ids.getFirst();
    return access.external(CHECKPOINT+id);
  }

  private SyncWindow window(UUID owner,Node folder,String token){
    if(token.isEmpty())return new SyncWindow(0,folder.revision(),true,"");
    try{
      if(token.startsWith(PAGE)){
        var id=UUID.fromString(token.substring(PAGE.length()));
        if(!token.equals(PAGE+id))throw new IllegalArgumentException();
        var pages=db.query("""
            SELECT * FROM public.file_pages WHERE id=? AND owner_id=? AND folder_id=? AND expires_at>clock_timestamp()
            """,(rs,n)->new SyncWindow(rs.getLong("from_revision"),rs.getLong("through_revision"),
                rs.getBoolean("initial"),rs.getString("last_name")),id,owner,folder.id());
        if(pages.size()!=1||pages.getFirst().through()>folder.revision())throw new IllegalArgumentException();
        return pages.getFirst();
      }
      if(!token.startsWith(CHECKPOINT))throw new IllegalArgumentException();
      var id=UUID.fromString(token.substring(CHECKPOINT.length()));
      if(!token.equals(CHECKPOINT+id))throw new IllegalArgumentException();
      var issued=db.queryForList("""
          SELECT revision FROM public.file_checkpoints WHERE id=? AND owner_id=? AND folder_id=?
          """,Long.class,id,owner,folder.id());
      if(issued.size()!=1)throw new IllegalArgumentException();
      return new SyncWindow(issued.getFirst(),folder.revision(),false,"");
    }catch(IllegalArgumentException invalid){throw new DavException(403,d("valid-sync-token"));}
  }

  record SyncMember(String name,Node item,boolean collection){}

  String sync(UUID owner,Node folder,String token,int limit,java.util.function.Consumer<SyncMember> emit){
    var page=window(owner,folder,access.internal(token));
    var names=db.queryForList("""
        SELECT name FROM (
          SELECT DISTINCT ON (name) name,node_id FROM public.file_changes
          WHERE parent_id=? AND revision>? AND revision<=? AND name>?
          ORDER BY name,revision DESC
        ) AS latest WHERE (NOT ? OR node_id IS NOT NULL) ORDER BY name LIMIT ?
        """,String.class,folder.id(),page.after(),page.through(),page.lastKey(),page.initial(),limit+1);
    for(var name:names.subList(0,Math.min(names.size(),limit))){
      SyncMember member=db.queryForObject("""
          SELECT c.node_id AS id,c.parent_id,c.name,c.version_id IS NULL AS folder,
            n.deleted_at IS NULL AND n.parent_id=c.parent_id AND n.name=c.name AS accessible,
            CASE WHEN c.node_id IS NULL THEN (
              SELECT p.folder_revision IS NOT NULL FROM public.file_changes p
              WHERE p.parent_id=c.parent_id AND p.name=c.name AND p.revision<c.revision AND p.node_id IS NOT NULL
              ORDER BY p.revision DESC LIMIT 1
            ) END AS removed_folder,
            COALESCE(c.folder_revision,0) AS revision,c.version_id AS current_version,c.dead,n.born_at,
            GREATEST(v.created_at,c.mapped_at) AS created_at,v.media_type,v.object_id,COALESCE(b.bytes,v.purged_bytes) AS bytes
          FROM public.file_changes c LEFT JOIN public.file_nodes n ON n.id=c.node_id
          LEFT JOIN public.file_versions v ON v.id=c.version_id
          LEFT JOIN public.file_objects b ON b.id=v.object_id
          WHERE c.parent_id=? AND c.name=? AND c.revision<=? ORDER BY c.revision DESC LIMIT 1
          """,(rs,n)->{
            if(rs.getObject("id")==null)return new SyncMember(name,null,rs.getBoolean("removed_folder"));
            // Replaying metadata through a mount must never resolve locks, ACLs or
            // properties for a resource which has left the authorized namespace.
            if(access.anchor()!=null&&!rs.getBoolean("accessible"))
              throw new DavException(403,d("valid-sync-token"));
            return new SyncMember(name,row(rs,n),rs.getBoolean("folder"));
          },folder.id(),name,page.through());
      emit.accept(member);
    }
    db.update("DELETE FROM public.file_pages WHERE folder_id=? AND expires_at<=clock_timestamp()",folder.id());
    if(names.size()<=limit)return checkpoint(folder.id(),page.through());
    var cursor=page.next(names.get(limit-1));
    return access.external(PAGE+db.queryForObject("""
        INSERT INTO public.file_pages(owner_id,folder_id,from_revision,through_revision,initial,last_name)
        VALUES (?,?,?,?,?,?)
        ON CONFLICT(owner_id,folder_id,from_revision,through_revision,initial,last_name)
        DO UPDATE SET expires_at=EXCLUDED.expires_at RETURNING id
        """,UUID.class,owner,folder.id(),cursor.after(),cursor.through(),cursor.initial(),cursor.lastKey()));
  }

  static boolean partial(String token){return token.startsWith(PAGE);}
  record Revision(UUID id,long bytes,String checksum,String mediaType,Instant created,boolean current){}
  record Removed(UUID id,UUID parent,String name,boolean folder,Instant deleted){}
  record Page<T>(List<T> items,Integer nextOffset){}

  private <T> Page<T> page(List<T> entries,int offset){
    boolean more=entries.size()>100;
    return new Page<>(List.copyOf(entries.subList(0,Math.min(100,entries.size()))),more?offset+100:null);
  }

  Page<Revision> history(UUID owner,List<String> path,HttpServletRequest request,int offset){
    return inspect(owner,path,request,node->{
      if(node.folder())throw new DavException(409,null);
      return page(db.query("""
          SELECT v.id,b.bytes,b.checksum,v.media_type,v.created_at FROM public.file_versions v
          JOIN public.file_objects b ON b.id=v.object_id WHERE v.node_id=? AND v.owner_id=?
          ORDER BY v.created_at DESC,v.id LIMIT 101 OFFSET ?
          """,(rs,i)->new Revision(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3),
              rs.getString(4),rs.getTimestamp(5).toInstant(),node.version().equals(rs.getObject(1,UUID.class))),
          node.id(),owner,offset),offset);
    });
  }

  Publication restore(UUID owner,List<String> path,UUID revision,HttpServletRequest request){
    return tx.execute(status->{
      var root=root(owner);
      var target=lookup(root,path);
      if(target.node()==null)throw new DavException(404,null);
      checkPublication(root,target,path,request);
      return restoreVersion(owner,target,revision);
    });
  }

  private Publication restoreVersion(UUID owner,Target target,UUID revision){
    requireCurrent(owner);
    record Value(UUID id,long length,String media){}
    var contents=db.query("""
        SELECT o.id,o.bytes,v.media_type FROM public.file_versions v
        JOIN public.file_objects o ON v.object_id=o.id
        WHERE v.owner_id=? AND v.node_id=? AND v.id=? AND o.state='PUBLISHED'
        """,(rs,n)->new Value(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3)),
        owner,target.node().id(),revision);
    if(contents.isEmpty())throw new DavException(404,null);
    var value=contents.getFirst();
    checkStored(target.name(),value.id(),value.media());
    if(db.update("UPDATE public.file_quota SET used=used+? WHERE owner_id=? AND ?<=quota-used-reserved",
        value.length(),owner,value.length())!=1)throw new DavException(507,d("quota-not-exceeded"));
    return commitRevision(owner,target,value.id(),value.media());
  }

  private Removed removed(ResultSet rs,int index)throws SQLException{
    return new Removed(rs.getObject("id",UUID.class),rs.getObject("parent_id",UUID.class),
        rs.getString("name"),rs.getBoolean("folder"),rs.getTimestamp("deleted_at").toInstant());
  }

  Page<Removed> trash(UUID owner,int offset){
    return tx.execute(status->{
      root(owner);
      return page(db.query("""
          SELECT * FROM public.file_nodes WHERE owner_id=? AND deleted_at IS NOT NULL
          AND purged_at IS NULL ORDER BY deleted_at DESC,id LIMIT 101 OFFSET ?
          """,this::removed,owner,offset),offset);
    });
  }

  private Removed removed(UUID owner,UUID id){
    var entries=db.query("""
        SELECT * FROM public.file_nodes WHERE owner_id=? AND id=? AND deleted_at IS NOT NULL AND purged_at IS NULL
        """,this::removed,owner,id);
    if(entries.isEmpty())throw new DavException(404,null);
    return entries.getFirst();
  }

  String recover(UUID owner,UUID id,HttpServletRequest request){
    return tx.execute(status->{
      var root=root(owner);
      var deleted=removed(owner,id);
      var parts=db.queryForList("""
          WITH RECURSIVE ancestors AS (
            SELECT id,parent_id,name,0 AS level FROM public.file_nodes WHERE id=? AND deleted_at IS NULL
            UNION ALL SELECT n.id,n.parent_id,n.name,a.level+1 FROM public.file_nodes n
              JOIN ancestors a ON a.parent_id=n.id WHERE n.deleted_at IS NULL
          ) SELECT name FROM ancestors WHERE parent_id IS NOT NULL ORDER BY level DESC
          """,String.class,deleted.parent());
      var path=new ArrayList<>(parts);path.add(deleted.name());
      var target=lookup(root,path);
      if(!target.parent().id().equals(deleted.parent())||target.node()!=null)throw new DavException(409,null);
      requireTokens(target.parent(),evaluate(root,path,request,null,true));
      db.update("UPDATE public.file_nodes SET deleted_at=NULL WHERE id=?",id);
      var restored=lookup(root,path);
      verifyDepth(restored.node(),path,false);
      if(deleted.folder()){
        remap(restored.node());
        change(target.parent(),target.name(),id,null);
      }
      else restoreVersion(owner,restored,restored.node().version());
      return href(path,deleted.folder());
    });
  }

  void purge(UUID owner,UUID id){
    tx.executeWithoutResult(status->{
      root(owner);
      removed(owner,id);
      requireCurrent(owner);
      // Retain only metadata required by already issued sync pages. Remove every
      // byte reference from the purged subtree, including prior revisions.
      long released=db.queryForObject("""
          WITH RECURSIVE subtree(id) AS (
            SELECT id FROM public.file_nodes WHERE id=?
            UNION ALL SELECT n.id FROM public.file_nodes n JOIN subtree s ON n.parent_id=s.id
          ), retired AS (
            UPDATE public.file_nodes SET deleted_at=COALESCE(deleted_at,now()),purged_at=now(),
              current_version=NULL,dead=NULL WHERE id IN (SELECT id FROM subtree) RETURNING id
          ), dropped AS (
            UPDATE public.file_versions v SET purged_bytes=b.bytes,object_id=NULL
            FROM public.file_objects b WHERE b.id=v.object_id AND v.node_id IN (SELECT id FROM retired)
            RETURNING v.purged_bytes
          ) SELECT COALESCE(sum(purged_bytes),0) FROM dropped
          """,Long.class,id);
      db.update("UPDATE public.file_quota SET used=used-? WHERE owner_id=?",released,owner);
      db.update("""
          UPDATE public.file_objects b SET state='CLEANUP',deadline=now()
          WHERE b.owner_id=? AND b.state='PUBLISHED'
            AND NOT EXISTS(SELECT 1 FROM public.file_versions v WHERE v.object_id=b.id)
          """,owner);
    });
  }
  byte[] search(UUID owner,List<String> path,HttpServletRequest request,org.w3c.dom.Element input,
      SearchRenderer render){
    return inspect(owner,path,request,arbiter->{
      String url=href(path,arbiter.folder());
      var query=new BasicSearch(this,url,input);
      Node scope;
      try{scope=lookup(root(owner),query.scope).node();}
      catch(DavException missing){throw new DavException(403,d("search-scope-valid"));}
      if(scope==null)throw new DavException(403,d("search-scope-valid"));
      var result=add(document(),d("multistatus"));
      if(query.schema){
        var record=add(result,d("response"));
        text(record,d("href"),url);
        text(record,d("status"),"HTTP/1.1 200 OK");
        BasicSearch.describe(record);
        return bytes(result.getOwnerDocument());
      }
      String sql="""
          WITH RECURSIVE scope(id,parts,level) AS (
            SELECT id,ARRAY[]::text[] COLLATE "C",0 FROM public.file_nodes
              WHERE owner_id=? AND id=? AND deleted_at IS NULL
            UNION ALL SELECT n.id,array_append(s.parts,n.name),s.level+1
              FROM public.file_nodes n JOIN scope s ON n.parent_id=s.id
              WHERE n.owner_id=? AND n.deleted_at IS NULL AND s.level<?
          )
          SELECT n.*,s.parts,GREATEST(v.created_at,n.mapped_at) AS created_at,v.media_type,v.object_id,b.bytes
          FROM scope s JOIN public.file_nodes n ON s.id=n.id
          LEFT JOIN public.file_versions v ON v.id=n.current_version
          LEFT JOIN public.file_objects b ON b.id=v.object_id
          WHERE n.owner_id=? AND
          """+query.predicate+" ORDER BY "+query.ordering+" LIMIT ?";
      var id=scope.id();
      var quota=quota(owner);
      db.query(sql,ps->{
        ps.setObject(1,owner);ps.setObject(2,id);ps.setObject(3,owner);
        ps.setInt(4,query.depth);ps.setObject(5,owner);
        int index=6;
        for(Object literal:query.values)ps.setObject(index++,literal);
        ps.setInt(index,query.limit+1);ps.setFetchSize(4);
      },(org.springframework.jdbc.core.ResultSetExtractor<Void>)rs->{
        int count=0;
        org.w3c.dom.Node arbiterHit=null;
        while(rs.next()){
          // A truncated result needs a 507 for the arbiter. RFC 4918 §14.24
          // permits each response href only once. Substitute the next ordered
          // match if the arbiter itself would also appear in the result page.
          boolean partial=count++==query.limit;
          if(partial&&arbiterHit!=null)result.removeChild(arbiterHit);
          if(!partial||arbiterHit!=null){
            var parts=new ArrayList<>(query.scope);
            parts.addAll(Arrays.asList((String[])rs.getArray("parts").getArray()));
            var item=row(rs,count);
            render.emit(result,item,parts,query.selection,quota);
            if(arbiter.id().equals(item.id()))arbiterHit=result.getLastChild();
          }
          if(partial){
            var truncated=add(result,d("response"));
            text(truncated,d("href"),url);
            text(truncated,d("status"),"HTTP/1.1 507 Insufficient Storage");
            add(add(truncated,d("error")),d("number-of-matches-within-limits"));
            break;
          }
        }
        return null;
      });
      return bytes(result.getOwnerDocument());
    });
  }

  interface SearchRenderer{
    void emit(org.w3c.dom.Element root,Node item,List<String> path,org.w3c.dom.Element selection,Quota quota);
  }
}
