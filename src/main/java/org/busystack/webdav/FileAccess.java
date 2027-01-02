package org.busystack.webdav;

import static org.busystack.dav.protocol.DavXml.*;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.*;
import javax.xml.namespace.QName;
import org.busystack.dav.config.DeploymentProperties;
import org.busystack.dav.identity.PrincipalDirectory;
import org.busystack.dav.http.DavUris;
import org.busystack.dav.protocol.*;
import org.busystack.dav.protocol.DavAcl.Privilege;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.RequestScope;
import org.w3c.dom.Element;

/** One immutable folder anchor per shared DAV request. All path resolution starts at that anchor. */
@Component
@RequestScope
class FileAccess {
  record Share(UUID folder,UUID owner,String name,boolean writable,String href){}
  private final JdbcTemplate db;
  private final DeploymentProperties deployment;
  private final HttpServletRequest request;
  private final String shares;
  private UUID actor,anchor,epoch;
  private int anchorDepth,anchorLength;
  private boolean writable;
  private PrincipalDirectory directory;

  FileAccess(JdbcTemplate db,DeploymentProperties deployment,HttpServletRequest request){
    this.db=db;this.deployment=deployment;this.request=request;
    shares=deployment.publicBaseUrl()+"/api/v1/shares/";
  }

  private static final String SHARES="""
      SELECT n.id,n.owner_id,n.name,a.writable,n.access_epoch FROM public.file_nodes n
      JOIN public.file_effective_access a ON a.folder_id=n.id
      JOIN public.accounts o ON n.owner_id=o.id AND o.enabled
      WHERE a.account_id=? AND n.owner_id<>? AND n.folder AND n.deleted_at IS NULL
      """;

  List<Share> shares(UUID actor) {
    var result=db.query(SHARES+" ORDER BY n.id LIMIT 1001",(rs,row)->
        new Share(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),
            rs.getBoolean(4),shares+rs.getString(1)+"/"),actor,actor);
    if(result.size()>1000)throw new DavException(507,d("number-of-matches-within-limits"));
    return result;
  }

  UUID open(UUID user){
    actor=user;
    var uri=request.getRequestURI();
    var prefix=URI.create(shares).getRawPath();
    if(!uri.startsWith(prefix))return user;
    String value=uri.substring(prefix.length()).split("/",2)[0];
    try{anchor=UUID.fromString(value);}catch(IllegalArgumentException malformed){throw new DavException(404,null);}
    if(!value.equals(anchor.toString()))throw new DavException(404,null);
    var owners=db.query(SHARES+" AND n.id=?",(rs,n)->{
      writable=rs.getBoolean(4);
      return rs.getObject(2,UUID.class);
    },actor,actor,anchor);
    if(owners.isEmpty())throw new DavException(404,null);
    return owners.getFirst();
  }

  UUID user(UUID owner){return actor==null?owner:actor;}
  UUID anchor(){return anchor;}
  String base(){return anchor==null?deployment.davRoot():shares+anchor+"/";}

  /** Must follow the durable owner lock, on both sides of a streamed transfer. */
  void check(UUID owner){
    if(anchor==null)return;
    var locked=db.queryForList("""
        SELECT access_epoch FROM public.file_nodes
        WHERE owner_id=? AND id=? AND deleted_at IS NULL AND folder FOR UPDATE
        """,UUID.class,owner,anchor);
    if(locked.isEmpty())throw new DavException(404,null);
    var access=db.query(SHARES+" AND n.id=? AND n.owner_id=?",(rs,n)->rs.getBoolean(4),
        actor,actor,anchor,owner);
    if(access.isEmpty())throw new DavException(404,null);
    if(epoch!=null&&!epoch.equals(locked.getFirst()))throw new DavException(412,null);
    epoch=locked.getFirst();
    writable=access.getFirst();
    // A mount may be moved between the two transactions of a PUT.
    // Measure its owner-relative path again under the current owner lock.
    var parts=db.queryForList("""
        WITH RECURSIVE ancestors AS (
          SELECT parent_id,name FROM public.file_nodes WHERE id=?
          UNION ALL SELECT n.parent_id,n.name FROM public.file_nodes n JOIN ancestors a ON n.id=a.parent_id
        ) SELECT name FROM ancestors WHERE parent_id IS NOT NULL
        """,String.class,anchor);
    anchorDepth=parts.size();
    anchorLength=URI.create(deployment.davRoot()).getRawPath().length()+
        parts.stream().mapToInt(segment->DavUris.encode(segment).length()+1).sum();
    admit();
  }

  // Reject unauthorized writes before parsing request conditions or bodies.
  // The authoritative transaction repeats this check under both account locks.
  void admit(){
    if(anchor==null)return;
    if(request.getMethod().equals("ACL"))throw DavAcl.denied(base(),"write-acl");
    if(!writable&&!Set.of("PROPFIND","REPORT","HEAD","GET","SEARCH","OPTIONS","UNLOCK").contains(request.getMethod()))
      throw DavAcl.denied(base(),"write");
  }

  void checkOwnerPath(List<String> path,boolean folder){
    int length=anchorLength+path.stream().mapToInt(segment->DavUris.encode(segment).length()+1).sum();
    if(anchorDepth+path.size()>128||length-(folder?0:1)>8192)throw new DavException(414,null);
  }

  PrincipalDirectory directory(UUID owner) {
    if(directory==null){
      UUID user=user(owner);
      var ids=db.queryForList("""
          SELECT g.principal_id FROM public.file_grants g JOIN public.file_nodes n ON n.id=g.folder_id
          WHERE n.owner_id=? UNION SELECT n.owner_id FROM public.file_nodes n
          JOIN public.file_effective_access a ON a.folder_id=n.id WHERE a.account_id=? LIMIT 10001
          """,UUID.class,user,user);
      if(ids.size()>10000)throw new DavException(507,d("number-of-matches-within-limits"));
      directory=new PrincipalDirectory(db,user,deployment.publicBaseUrl()+"/api/v1/principals/",
          Set.copyOf(ids),id->Map.of());
    }
    return directory;
  }

  private static final String CHECKPOINT="urn:busystack:shared:";
  private static final String PAGE="urn:busystack:shared-page:";
  String external(String token){
    if(anchor==null)return token;
    UUID id=db.queryForObject("""
        INSERT INTO public.file_shared_tokens(folder_id,account_id,epoch,internal_token) VALUES (?,?,?,?)
        ON CONFLICT(folder_id,account_id,epoch,internal_token)
        DO UPDATE SET expires_at=EXCLUDED.expires_at,
            id=CASE WHEN file_shared_tokens.expires_at<=clock_timestamp() THEN EXCLUDED.id
                ELSE file_shared_tokens.id END RETURNING id
        """,UUID.class,anchor,actor,epoch,token);
    return (FileTree.partial(token)?PAGE:CHECKPOINT)+id;
  }
  static boolean partial(String value){return value.startsWith(PAGE);}
  String internal(String token){
    if(anchor==null||token.isEmpty())return token;
    try{
      String prefix=partial(token)?PAGE:CHECKPOINT;
      if(!token.startsWith(prefix))throw new IllegalArgumentException();
      var id=UUID.fromString(token.substring(prefix.length()));
      if(!token.equals(prefix+id))throw new IllegalArgumentException();
      var values=db.queryForList("""
          SELECT internal_token FROM public.file_shared_tokens
          WHERE id=? AND folder_id=? AND account_id=? AND epoch=? AND expires_at>clock_timestamp()
          """,String.class,id,anchor,actor,epoch);
      if(values.size()!=1||FileTree.partial(values.getFirst())!=partial(token))throw new IllegalArgumentException();
      return values.getFirst();
    }catch(IllegalArgumentException invalid){throw new DavException(403,d("valid-sync-token"));}
  }

  private static Privilege supported(boolean folder){
    var read=new Privilege("read","Read data and visible properties",false,
        new Privilege("read-current-user-privilege-set","Read your privileges",true),
        new Privilege("read-acl","Read visible access entries",true));
    // RFC 3744 §§3.9–3.12. Even a non-collection's write aggregate
    // contains bind and unbind. These abstract names convey no extra methods.
    var write=new Privilege("write","Edit properties and supported data or membership",false,
        new Privilege("write-properties","Change writable properties",true),
        new Privilege("write-content","Replace existing file contents",true),
        new Privilege("bind","Create members of a collection",true),
        new Privilege("unbind","Remove members of a collection",true));
    var unlock=new Privilege("unlock","Remove locks held by others",false);
    if(!folder)return new Privilege("all","All file privileges",false,read,write,unlock);
    return new Privilege("all","All folder privileges",false,read,write,unlock,
        new Privilege("write-acl","Manage sharing",false));
  }

  record Grant(UUID root,UUID target,boolean write){}
  List<Grant> grants(UUID node){
    if(anchor!=null)return db.query("""
        SELECT g.* FROM public.file_grants g WHERE g.folder_id=? AND
        (g.principal_id=? OR EXISTS(SELECT FROM public.sharing_group_members m
        WHERE m.group_id=g.principal_id AND m.account_id=?)) ORDER BY g.position
        """,this::grant,anchor,actor,actor);
    return db.query("""
        WITH RECURSIVE chain(id,parent_id,level) AS (
          SELECT id,parent_id,0 FROM public.file_nodes WHERE id=?
          UNION ALL SELECT n.id,n.parent_id,c.level+1 FROM public.file_nodes n JOIN chain c ON n.id=c.parent_id
        ) SELECT g.* FROM public.file_grants g JOIN chain c ON g.folder_id=c.id ORDER BY c.level,g.position
        """,this::grant,node);
  }

  private Grant grant(java.sql.ResultSet rs,int n)throws java.sql.SQLException{
    return new Grant(rs.getObject("folder_id",UUID.class),rs.getObject("principal_id",UUID.class),rs.getBoolean("writable"));
  }

  Set<UUID> principals(UUID owner,UUID node){
    var ids=new LinkedHashSet<UUID>();ids.add(owner);
    grants(node).forEach(grant->ids.add(grant.target));
    return ids;
  }

  void properties(Element props,QName key,UUID owner,FileTree.Node node,
      java.util.function.Function<UUID,String> path){
    // Abstract children explain the coarse grants. They cannot appear as
    // individual privileges in an ACE or current-user-privilege-set.
    var effective=new LinkedHashSet<>(List.of(d("read")));
    if(anchor==null||writable)effective.add(d("write"));
    if(anchor==null){
      effective.add(d("all"));
      effective.add(d("unlock"));
      if(node.folder())effective.add(d("write-acl"));
    }
    var directory=directory(owner);
    var entries=new ArrayList<DavAcl.Ace>();
    entries.add(new DavAcl.Ace(directory.href(owner),Set.of(d("all")),true,null));
    if(key.equals(d("acl"))||key.equals(d("inherited-acl-set")))
      for(var grant:grants(node.id())){
        String inherited=grant.root.equals(node.id())?null:path.apply(grant.root);
        entries.add(new DavAcl.Ace(directory.href(grant.target),grant.write?Set.of(d("read"),d("write")):
            Set.of(d("read")),false,inherited));
      }
    DavAcl.render(props,key,supported(node.folder()),effective,entries);
  }

  void replace(UUID owner,FileTree.Node node,Element body){
    if(anchor!=null||!node.folder())throw DavAcl.denied(base(),"write-acl");
    var entries=DavAcl.parseGrants(body,owner,supported(true),
        value->directory(owner).grantTarget(value,deployment.publicBaseUrl()));
    for(var privileges:entries.values())
      if(!privileges.contains(d("read"))||!Set.of(d("read"),d("write")).containsAll(privileges))
        throw new DavException(403,d("no-ace-conflict"));
    var current=grants(node.id()).stream().filter(g->g.root.equals(node.id())).toList();
    var desired=entries.entrySet().stream().map(e->new Grant(node.id(),e.getKey(),e.getValue().contains(d("write")))).toList();
    if(current.equals(desired))return;
    db.update("DELETE FROM public.file_grants WHERE folder_id=?",node.id());
    int i=0;
    for(var grant:desired)db.update("""
        INSERT INTO public.file_grants(folder_id,principal_id,writable,position) VALUES (?,?,?,?)
        """,node.id(),grant.target,grant.write,i++);
    db.update("UPDATE public.file_nodes SET access_epoch=gen_random_uuid() WHERE id=?",node.id());
    db.update("DELETE FROM public.file_shared_tokens WHERE folder_id=?",node.id());
  }

  void unshareTree(UUID root){
    db.update("""
        WITH RECURSIVE removed(id) AS (
          SELECT id FROM public.file_nodes WHERE id=?
          UNION ALL SELECT n.id FROM public.file_nodes n JOIN removed p ON n.parent_id=p.id
        ), grants AS (
          DELETE FROM public.file_grants WHERE folder_id IN (SELECT id FROM removed) RETURNING folder_id
        ), expired AS (
          DELETE FROM public.file_shared_tokens WHERE folder_id IN (SELECT folder_id FROM grants)
        ) UPDATE public.file_nodes SET access_epoch=gen_random_uuid() WHERE id IN (SELECT folder_id FROM grants)
        """,root);
  }
}
