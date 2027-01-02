package org.busystack.webdav;

import static org.busystack.dav.protocol.DavXml.*;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import javax.xml.namespace.QName;
import org.busystack.dav.http.*;
import org.busystack.dav.identity.PrincipalDirectory;
import org.busystack.dav.protocol.*;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.w3c.dom.Element;

@Controller
class FilesController {
  private final FileAccess access;
  private final FileTree tree;
  private final BlobStore blobs;
  private final DownloadScanner scanner;
  private final UploadPolicy uploadPolicy;

  FilesController(FileTree tree,BlobStore blobs,FileAccess access,DownloadScanner scanner,UploadPolicy uploadPolicy){
    this.uploadPolicy=uploadPolicy;
    this.access=access;this.tree=tree;this.blobs=blobs;this.scanner=scanner;
  }

  @RequestMapping(value="/api/v1/principals/**",method=org.springframework.web.bind.annotation.RequestMethod.OPTIONS)
  void principalOptions(HttpServletRequest request,HttpServletResponse response,Authentication auth)throws IOException {
    principal(request,response,auth);
  }

  @RequestMapping("/api/v1/principals/**")
  void principal(HttpServletRequest request,HttpServletResponse response,Authentication auth)throws IOException {
    var actor=UUID.fromString(auth.getName());
    response.setHeader("Cache-Control","no-store");
    try {
      uncoded(request,response);
      boolean options=request.getMethod().equals("OPTIONS");
      if(options)requireEmpty(request);
      byte[] body=options?null:xmlBody(request);
      var result=tree.principalRead(actor,directory->{
        var id=directory.target(request.getRequestURI());
        if(options)return null;
        var depths=Collections.list(request.getHeaders("Depth"));
        if(request.getMethod().equals("PROPFIND")){
          var selection=propfind(body,request.getContentType());
          if(depths.size()!=1||!Set.of("0","1").contains(depths.getFirst()))
            throw new DavException(403,d("propfind-finite-depth"));
          var root=add(document(),d("multistatus"));
          directory.describe(root,id,selection,ExpandProperty.depth(depths));
          return new PrincipalDirectory.Result(207,root);
        }
        if(!request.getMethod().equals("REPORT")){
          response.setHeader("Allow","OPTIONS, PROPFIND, REPORT");
          throw new DavException(405,null);
        }
        return directory.report(parse(body,request.getContentType()),depths,true,id,Set.of(id==null?actor:id),
            (parent,href,props)->resolveReference(parent,actor,directory,href,props));
      });
      if(options){
        response.setHeader("Allow","OPTIONS, PROPFIND, REPORT");
        response.setHeader("DAV","access-control");
      }else xml(response,result.status(),bytes(result.body().getOwnerDocument()));
    }catch(DavException failure){
      if(failure.condition()==null)response.setStatus(failure.status());
      else{
        var error=add(document(),d("error"));
        add(error,failure.condition());
        xml(response,failure.status(),bytes(error.getOwnerDocument()));
      }
    }
  }

  private void canonicalCollection(HttpServletRequest request,HttpServletResponse response,List<String> path){
    if(!request.getRequestURI().endsWith("/"))
      response.setHeader("Content-Location",tree.href(path,true));
  }

  private static void requireEmpty(HttpServletRequest request)throws IOException{
    // Reading a byte also covers HTTP/2 and chunked requests of unknown length.
    if(request.getContentLengthLong()>0||request.getInputStream().read()!=-1)
      throw new DavException(415,null);
  }

  // No receiver in this namespace decodes a content coding. Never store
  // coded bytes and later serve them as an unencoded representation.
  static void uncoded(HttpServletRequest request,HttpServletResponse response){
    for(String coding:Collections.list(request.getHeaders("Content-Encoding"))){
      for(String name:coding.split(",",-1))if(!name.isBlank()&&!"identity".equalsIgnoreCase(name.trim())){
        response.setHeader("Accept-Encoding","identity");
        throw new DavException(415,null);
      }
    }
  }

  private static byte[] xmlBody(HttpServletRequest request)throws IOException{
    if(Collections.list(request.getHeaders("Content-Type")).size()>1)throw new DavException(400,null);
    var bytes=request.getInputStream().readNBytes(MAX_REQUEST+1);
    var type=request.getContentType();
    if(bytes.length>0&&type!=null&&!Set.of("text/xml","application/xml").contains(
        type.split(";",2)[0].trim().toLowerCase(Locale.ROOT)))throw new DavException(415,null);
    return bytes;
  }

  private static Element propfind(byte[] body,String contentType){
    if(body.length==0)return null;
    var request=parse(body,contentType);
    // RFC 4918 §§14.20, 17 and Appendix A.3. The selector is exclusive.
    // Its optional include may precede or follow allprop.
    if(!is(request,DAV,"propfind")||children(request,DAV,"allprop","propname","prop").size()!=1
        ||child(request,DAV,"include")!=null&&child(request,DAV,"allprop")==null)
      throw new DavException(400,null);
    if(!scalarText(request).isBlank())throw new DavException(400,null);
    for(var command:children(request,DAV,"allprop","propname","prop","include")){
      if(!scalarText(command).isBlank())throw new DavException(400,null);
      if((is(command,DAV,"prop")||is(command,DAV,"include"))
          &&children(command).stream().anyMatch(item->!scalarText(item).isBlank()))
        throw new DavException(400,null);
    }
    return request;
  }

  private void resolveReference(Element parent,UUID actor,PrincipalDirectory directory,String href,Element props) {
    String raw=tree.rawPath(href);
    String base=java.net.URI.create(directory.href(null)).getRawPath();
    if(raw.startsWith(base)||raw.equals(base.substring(0,base.length()-1))){
      directory.describe(parent,directory.target(raw),props,0);
      return;
    }
    var parts=tree.path(href);
    properties(actor,parent,tree.reference(actor,parts),parts,props,tree.quota(actor));
  }

  private void walk(UUID actor,Element multi,FileTree.Node item,List<String> parts,
      Element selection,FileTree.Quota quota,int depth){
    properties(actor,multi,item,parts,selection,quota);
    if(depth==0||!item.folder())return;
    for(var member:tree.childrenOf(item)){
      var child=new ArrayList<>(parts);
      child.add(member.name());
      walk(actor,multi,member,child,selection,quota,depth-1);
    }
  }

  private void matchDescendants(UUID owner,Element multi,FileTree.Node folder,List<String> parts,
      FileTree.Quota quota,PrincipalDirectory.MemberMatch match) {
    for (var item : tree.childrenOf(folder)) {
      var path = new ArrayList<>(parts);
      path.add(item.name());
      match.member(multi,tree.href(path,item.folder()),
          (parent,selection) -> properties(owner,parent,item,path,selection,quota));
      if (item.folder()) matchDescendants(owner,multi,item,path,quota,match);
    }
  }

  // Explicit mapping prevents MVC's synthetic OPTIONS response from hiding DAV capabilities.
  @RequestMapping(value={"/dav/**","/api/v1/shares/{folder}/**"},method=org.springframework.web.bind.annotation.RequestMethod.OPTIONS)
  void options(HttpServletRequest request,HttpServletResponse response,Authentication auth)throws IOException {
    handle(request,response,auth);
  }

  @RequestMapping({"/dav/**","/api/v1/shares/{folder}/**"})
  void handle(HttpServletRequest request,HttpServletResponse response,Authentication auth)throws IOException {
    UUID owner;
    List<String> path;
    try{
      owner=access.open(UUID.fromString(auth.getName()));
      path=tree.path(request.getRequestURI());
    }catch(DavException invalid){
      response.setStatus(invalid.status());
      return;
    }
    try{
      if(!Set.of("GET","HEAD").contains(request.getMethod()))response.setHeader("Cache-Control","no-store");
      access.admit();
      uncoded(request,response);
      if(Set.of("GET","HEAD","OPTIONS","COPY","MOVE","DELETE","UNLOCK").contains(request.getMethod()))
        requireEmpty(request);
      switch(request.getMethod()){
        case "OPTIONS" -> {
          var supported=tree.capabilities(owner,path,request);
          if(supported.collection())canonicalCollection(request,response,path);
          response.setHeader("Allow",String.join(", ",supported.methods()));
          response.setHeader("DAV","1, 2, 3, access-control, extended-mkcol"+
              (supported.collection()?", sync-collection":""));
          if(supported.methods().contains("SEARCH"))response.setHeader("DASL","<DAV:basicsearch>");
        }
        case "SEARCH" -> {
          var input=parse(xmlBody(request),request.getContentType());
          xml(response,207,tree.search(owner,path,request,input,(root,item,parts,props,quota)->properties(owner,root,item,parts,props,quota)));
        }
        case "MKCOL" -> {
          byte[] body=xmlBody(request);
          var mkcol=ExtendedMkcol.read(body,request.getContentType(),Set.of(d("collection")),
              key->DAV.equals(key.getNamespaceURI())&&!key.equals(d("displayname")));
          if(mkcol.failure()!=null){
            xml(response,403,bytes(mkcol.failure().getOwnerDocument()));
            return;
          }
          tree.createFolder(owner,path,request,mkcol.values());
          canonicalCollection(request,response,path);
          response.setStatus(201);
        }
        case "PUT" -> {
          var posted=tree.put(owner,path,request);
          response.setStatus(posted.created()?201:204);
          response.setHeader("ETag",posted.tag());
        }
        case "GET","HEAD" -> {
          var download=tree.download(owner,path,request);
          try{stream(request,response,download.node());}
          finally{tree.finished(download);}
        }
        case "COPY","MOVE" -> response.setStatus(tree.transfer(owner,path,request)?201:204);
        case "DELETE" -> {
          tree.delete(owner,path,request);response.setStatus(204);
        }
        case "LOCK" -> {
          byte[] body=xmlBody(request);
          var result=tree.lock(owner,path,request,body);
          var lock=result.value();
          var root=add(document(),d("prop"));
          var discovery=add(root,d("lockdiscovery"));
          for(var item:result.discovery()){
            long remaining=item.lock().token().equals(lock.token())?result.lifetime():
                Math.max(0,item.lock().expires().getEpochSecond()-Instant.now().getEpochSecond());
            describeLock(discovery,item.lock(),item.href(),remaining);
          }
          response.setHeader("Timeout","Second-"+result.lifetime());
          if(body.length>0)response.setHeader("Lock-Token","<"+lock.uri()+">");
          xml(response,result.created()?201:200,bytes(root.getOwnerDocument()));
        }
        case "UNLOCK" -> {tree.unlock(owner,path,request);response.setStatus(204);}
        case "ACL" -> {
          var acl=parse(xmlBody(request),request.getContentType());
          tree.acl(owner,path,request,acl);
          response.setStatus(200);
        }
        case "PROPPATCH" -> {
          var body=parse(xmlBody(request),request.getContentType());
          var edits=PropertyUpdate.parseRequest(body,
              key->DAV.equals(key.getNamespaceURI())&&!key.equals(d("displayname")));
          xml(response,207,tree.patch(owner,path,request,edits));
        }
        case "REPORT" -> {
          var report=parse(xmlBody(request),request.getContentType());
          var depths=Collections.list(request.getHeaders("Depth"));
          if(PrincipalDirectory.handles(report)||is(report,DAV,"expand-property")){
            var result=tree.inspect(owner,path,request,node->{
              var directory=tree.directory(owner);
              if(is(report,DAV,"principal-match")) {
                if (!node.folder()) throw new DavException(403,d("supported-report"));
                var match=directory.memberMatch(report,depths);
                var multi=add(document(),d("multistatus"));
                // The file namespace contains no principal resources. Its owner and
                // dead properties can, however, identify either an account or a group.
                if (!match.self()) matchDescendants(owner,multi,node,path,tree.quota(owner),match);
                return new PrincipalDirectory.Result(207,multi);
              }
              if(!is(report,DAV,"expand-property"))
                return directory.report(report,depths,false,null,access.principals(owner,node.id()),null);
              var expand=new ExpandProperty(report);
              var multi=add(document(),d("multistatus"));
              walk(owner,multi,node,path,expand.selection(),tree.quota(owner),ExpandProperty.depth(depths));
              expand.expand(multi,(parent,href,props)->resolveReference(parent,owner,directory,href,props));
              return new PrincipalDirectory.Result(207,multi);
            });
            xml(response,result.status(),bytes(result.body().getOwnerDocument()));
            return;
          }
          if(!is(report,DAV,"sync-collection"))throw new DavException(403,d("supported-report"));
          if(!depths.isEmpty()&&!depths.equals(List.of("0")))throw new DavException(400,null);
          SyncWindow.validate(report);
          if(!"1".equals(scalarText(required(report,DAV,"sync-level"))))
            throw new DavException(403,d("sync-traversal-supported"));
          var token=scalarText(required(report,DAV,"sync-token"));
          int limit=SyncWindow.limit(report,500);
          var data=tree.inspect(owner,path,request,folder->{
            if(!folder.folder())throw new DavException(403,d("supported-report"));
            var root=add(document(),d("multistatus"));
            var quota=tree.quota(owner);
            String next=tree.sync(owner,folder,token,limit,member->{
              var item=member.item();
              var relative=new ArrayList<>(path);relative.add(member.name());
              if(item==null){
                var missing=add(root,d("response"));
                text(missing,d("href"),tree.href(relative,member.collection()));
                text(missing,d("status"),"HTTP/1.1 404 Not Found");
              }else properties(owner,root,item,relative,report,quota);
            });
            SyncWindow.finish(root,tree.href(path,true),next,FileTree.partial(next)||FileAccess.partial(next));
            return bytes(root.getOwnerDocument());
          });
          xml(response,207,data);
        }
        case "PROPFIND" -> {
          byte[] body=xmlBody(request);
          Element selection=propfind(body,request.getContentType());
          if(Collections.list(request.getHeaders("Depth")).size()>1)throw new DavException(400,null);
          String depth=request.getHeader("Depth");
          if(depth!=null&&!depth.equalsIgnoreCase("infinity")&&!Set.of("0","1").contains(depth))throw new DavException(400,null);
          byte[] data=tree.inspect(owner,path,request,node->{
            if(node.folder()){
              if(depth==null||depth.equalsIgnoreCase("infinity"))throw new DavException(403,d("propfind-finite-depth"));
              canonicalCollection(request,response,path);
            }
            var root=add(document(),d("multistatus"));
            var quota=tree.quota(owner);
            walk(owner,root,node,path,selection,quota,node.folder()?Integer.parseInt(depth):0);
            return bytes(root.getOwnerDocument());
          });
          xml(response,207,data);
        }
        default -> throw new DavException(405,null);
      }
    }catch(IOException|java.io.UncheckedIOException|software.amazon.awssdk.core.exception.SdkException unavailable){
      // Spring can classify EOFException as a disconnected client, leaving an
      // untouched success status. A short object read also leaves buffered data.
      // Once the response is on the wire, terminate the truncated transfer.
      if(response.isCommitted())throw new IOException("Interrupted file transfer");
      var retained=new LinkedHashMap<String,List<String>>();
      for(String name:response.getHeaderNames()){
        if(!Set.of("content-length","content-range","content-disposition","content-type","etag",
            "last-modified","accept-ranges").contains(name.toLowerCase(Locale.ROOT)))
          retained.put(name,List.copyOf(response.getHeaders(name)));
      }
      response.reset();
      retained.forEach((name,values)->values.forEach(value->response.addHeader(name,value)));
      response.setHeader("Cache-Control","no-store");
      response.setStatus(503);
      response.setContentLength(0);
    }catch(FileTree.MemberFailure blocked){
      var multi=add(document(),d("multistatus"));
      var member=add(multi,d("response"));
      text(member,d("href"),blocked.href);
      var failure=blocked.failure;
      var reason=org.springframework.http.HttpStatus.valueOf(failure.status()).getReasonPhrase();
      text(member,d("status"),"HTTP/1.1 "+failure.status()+" "+reason);
      if(failure.condition()!=null)
        DavErrors.append(member,failure.condition(),failure.failingHref(),failure.requiredPrivilege());
      xml(response,207,bytes(multi.getOwnerDocument()));
    }catch(DavException failure){
      if ("LOCK".equals(request.getMethod()) && failure.status()==423 && failure.failingHref()!=null
          && d("no-conflicting-lock").equals(failure.condition())) {
        var multi=add(document(),d("multistatus"));
        var conflict=add(multi,d("response"));
        text(conflict,d("href"),failure.failingHref());
        text(conflict,d("status"),"HTTP/1.1 423 Locked");
        DavErrors.append(conflict,failure.condition(),failure.failingHref(),null);
        var target=tree.href(tree.path(request.getRequestURI()),true);
        if (!target.equals(failure.failingHref())) {
          var parent=add(multi,d("response"));
          text(parent,d("href"),target);
          text(parent,d("status"),"HTTP/1.1 424 Failed Dependency");
        }
        xml(response,207,bytes(multi.getOwnerDocument()));
        return;
      }
      if(failure.status()==405)response.setHeader("Allow",String.join(", ",tree.capabilities(owner,path,null).methods()));
      if(failure.condition()!=null){
        var error=DavErrors.append(document(),failure.condition(),failure.failingHref(),failure.requiredPrivilege());
        xml(response,failure.status(),bytes(error.getOwnerDocument()));
      }else response.setStatus(failure.status());
    }
  }

  private static void xml(HttpServletResponse response,int code,byte[] data)throws IOException{
    response.setStatus(code);
    response.setContentType("application/xml;charset=UTF-8");
    response.setContentLengthLong(data.length);
    response.getOutputStream().write(data);
  }

  // Clamp decimal fields beyond the largest representable file, including
  // suffix lengths and final offsets which still describe satisfiable ranges.
  private static long position(String digits){
    if(digits.isEmpty())throw new NumberFormatException();
    long result=0;
    for(int i=0;i<digits.length();i++){
      int digit=digits.charAt(i)-'0';
      if(result>(Long.MAX_VALUE-digit)/10)return Long.MAX_VALUE;
      result=result*10+digit;
    }
    return result;
  }

  void stream(HttpServletRequest request,HttpServletResponse response,FileTree.Node node)throws IOException{
    Instant modified=ModificationDates.effective(node.modified(),Instant.now());
    response.setHeader("ETag",node.etag());
    response.setHeader("Last-Modified",HttpDateValues.format(modified));
    response.setHeader("Accept-Ranges","bytes");
    // File names and media metadata are controlled by the writer, including
    // shared-folder authors. Never suggest an executable extension to a browser.
    response.setHeader("Content-Disposition",uploadPolicy.textOnly()
        ?"attachment; filename=\"download.txt\"":"attachment; filename=\"download.bin\"");
    if(HttpConditions.notModified(request,node.etag(),modified)){response.setStatus(304);return;}
    long start=0,count=node.length();
    String selectedRange=null;
    boolean head=request.getMethod().equals("HEAD");
    var range=request.getHeader("Range");
    var gate=request.getHeader("If-Range");
    // RFC 9110 §§8.8.2.2, 13.1.5. The store can publish several versions
    // in a second. Only the current strong ETag can authorize a resume.
    if(!head&&range!=null&&range.regionMatches(true,0,"bytes=",0,6)&&!range.contains(",")
        && Collections.list(request.getHeaders("Range")).size()==1
        && (gate==null||gate.equals(node.etag())&&Collections.list(request.getHeaders("If-Range")).size()==1)){
      try{
        // RFC 9110 §14.1.1, verified EID 7306. OWS follows the equals
        // sign, but cannot separate the decimal positions or the hyphen.
        int offset=6;
        while(offset<range.length()&&(range.charAt(offset)==' '||range.charAt(offset)=='\t'))offset++;
        String spec=range.substring(offset);
        if(!spec.matches("[0-9]*-[0-9]*"))throw new NumberFormatException();
        var pair=spec.split("-",-1);
        long suffix=pair[0].isEmpty()?position(pair[1]):-1;
        // A positive suffix is satisfiable even on an empty file (§14.1.2).
        // No valid last position exists for Content-Range. Ignore this Range
        // under §14.2 and send the complete empty representation instead.
        if(count!=0||suffix<=0){
          start=suffix>=0?Math.max(0,count-suffix):position(pair[0]);
          long end=pair[0].isEmpty()||pair[1].isEmpty()?count-1:Math.min(count-1,position(pair[1]));
          if(start<0||start>end||start>=count)throw new NumberFormatException();
          selectedRange="bytes "+start+"-"+end+"/"+count;
          count=end-start+1;
        }
      }catch(NumberFormatException invalid){
        response.setStatus(416);response.setHeader("Content-Range","bytes */"+count);return;
      }
    }
    if(!head){
      try{scanner.verify(blobs,node.blob(),node.length());}
      catch(DavException blocked){
        response.setHeader("Cache-Control","no-store");
        throw blocked;
      }
    }
    if(selectedRange!=null){
      response.setStatus(206);
      response.setHeader("Content-Range",selectedRange);
    }
    response.setContentType(node.type());
    response.setContentLengthLong(count);
    if(!head)blobs.read(node.blob(),start,count,response.getOutputStream());
  }

  private void properties(UUID actor,Element root,FileTree.Node node,List<String> path,Element selection,FileTree.Quota quota){
    var response=add(root,d("response"));
    text(response,d("href"),tree.href(path,node.folder()));
    var prop=selection==null?null:child(selection,DAV,"prop");
    boolean names=selection!=null&&child(selection,DAV,"propname")!=null;
    Set<QName> valid=FileProperties.live(node.folder());
    if(node.created()==null)valid.remove(d("creationdate"));
    var dead=PropertyUpdate.decode(node.dead());
    valid.addAll(dead.keySet());
    Set<QName> wanted=new LinkedHashSet<>();
    if(prop!=null)for(var item:children(prop))wanted.add(name(item));
    else{
      wanted.addAll(valid);
      if(!names)wanted.removeAll(DavAcl.PROPERTIES);
      if(!names)wanted.removeAll(Set.of(d("owner"),d("current-user-principal"),d("principal-collection-set"),d("supported-method-set"),d("supported-query-grammar-set"),d("quota-used-bytes"),d("quota-available-bytes"),d("sync-token"),d("supported-report-set")));
      var include=selection==null?null:child(selection,DAV,"include");
      if(include!=null)for(var item:children(include))wanted.add(name(item));
    }
    for(boolean found:new boolean[]{true,false}){
      var keys=wanted.stream().filter(k->valid.contains(k)==found).toList();
      if(keys.isEmpty()&&(!wanted.isEmpty()||!found))continue;
      var status=add(response,d("propstat"));var values=add(status,d("prop"));
      for(var key:keys){
        if(!found||names){add(values,key);continue;}
        if(DavAcl.PROPERTIES.contains(key)){access.properties(values,key,actor,node,tree::rootHref);continue;}
        if(dead.containsKey(key)){appendCopy(values,parse(dead.get(key)));continue;}
        switch(key.getLocalPart()){
          case "supported-method-set" -> {
            var methods=add(values,key);
            for(var method:FileProperties.methods(node.folder(),path.isEmpty(),access.anchor()!=null))
              add(methods,d("supported-method")).setAttribute("name",method);
          }
          case "supported-query-grammar-set" ->
              add(add(add(add(values,key),d("supported-query-grammar")),d("grammar")),d("basicsearch"));
          case "sync-token" -> text(values,key,tree.checkpoint(node.id(),node.revision()));
          case "current-user-principal" -> text(add(values,key),d("href"),tree.directory(actor).href(access.user(actor)));
          case "owner" -> text(add(values,key),d("href"),tree.directory(actor).href(actor));
          case "principal-collection-set" -> text(add(values,key),d("href"),tree.directory(actor).href(null));
          case "supported-report-set" -> {
            var reports=add(values,key);
            for(var report:PrincipalDirectory.REPORTS)
              if(node.folder()||!report.equals(d("principal-match")))
                add(add(add(reports,d("supported-report")),d("report")),report);
            if(node.folder())add(add(add(reports,d("supported-report")),d("report")),d("sync-collection"));
          }
          case "creationdate" -> text(values,key,node.created().toString());
          case "displayname" -> text(values,key,node.parent()==null?"Files":node.name());
          case "resourcetype" -> {var type=add(values,key);if(node.folder())add(type,d("collection"));}
          case "getetag" -> text(values,key,node.etag());
          case "getcontentlength" -> text(values,key,Long.toString(node.length()));
          case "getcontenttype" -> text(values,key,node.type());
          case "getlastmodified" -> text(values,key,HttpDateValues.format(ModificationDates.effective(node.modified(),Instant.now())));
          case "quota-used-bytes" -> text(values,key,Long.toString(quota.used()+quota.reserved()));
          case "quota-available-bytes" -> text(values,key,Long.toString(quota.maximum()-quota.used()-quota.reserved()));
          case "supportedlock" -> {
            var supported=add(values,key);
            for(String scope:List.of("shared","exclusive")){
              var type=add(supported,d("lockentry"));
              add(add(type,d("lockscope")),d(scope));
              add(add(type,d("locktype")),d("write"));
            }
          }
          case "lockdiscovery" -> {
            var discovery=add(values,key);
            for(var lock:tree.locks(node))describeLock(discovery,lock,tree.lockHref(lock),
                Math.max(0,lock.expires().getEpochSecond()-Instant.now().getEpochSecond()));
          }
          default -> throw new IllegalStateException();
        }
      }
      text(status,d("status"),found?"HTTP/1.1 200 OK":"HTTP/1.1 404 Not Found");
    }
  }

  private static void describeLock(Element discovery,FileTree.Lock lock,String href,long seconds){
    var active=add(discovery,d("activelock"));
    add(add(active,d("locktype")),d("write"));
    add(add(active,d("lockscope")),d(lock.shared()?"shared":"exclusive"));
    text(active,d("depth"),lock.recursive()?"infinity":"0");
    if(lock.owner()!=null)appendCopy(active,parse(lock.owner()));
    text(active,d("timeout"),"Second-"+seconds);
    text(add(active,d("locktoken")),d("href"),lock.uri());
    text(add(active,d("lockroot")),d("href"),href);
  }
}
