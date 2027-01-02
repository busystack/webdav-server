package org.busystack.webdav;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.http.HttpDateValues;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.w3c.dom.Element;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "busystack.public-base-url=https://calendar.example/team",
      "busystack.issuer=https://calendar.example/team",
      "busystack.dav.digest-enabled=true"
    })
@org.springframework.test.annotation.DirtiesContext(
    classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class FileTreeIT {
  @Test
  void aclGrantsIgnoreExtensionCommandsWithoutExecutingNestedInstructions()throws Exception{
    var extension="<x:extension xmlns:x='urn:fixture'><set><prop><getetag/></prop></set>"
        +"<ace><deny/></ace><propname/></x:extension>";
    var create="<mkcol xmlns='DAV:'>"+extension+"<set>"+extension
        +"<prop><resourcetype><collection/></resourcetype></prop></set></mkcol>";
    String path="/extensions/";
    assertThat(sendAs("MKCOL",path,create,aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(201);
    var acl="<acl xmlns='DAV:'>"+extension+"<ace>"+extension+"<principal><href>/team/api/v1/principals/"
        +bob+"/</href></principal><grant><privilege><read/></privilege></grant></ace></acl>";
    assertThat(sendAs("ACL",path,acl,aliceAuth).statusCode()).isEqualTo(200);
    var patch="<propertyupdate xmlns='DAV:'>"+extension+"<set>"+extension
        +"<prop><x:opaque xmlns:x='urn:fixture'>before"+extension+"after</x:opaque></prop></set></propertyupdate>";
    assertThat(sendAs("PROPPATCH",path,patch,aliceAuth).body()).contains("200 OK");
    var read="<propfind xmlns='DAV:'>"+extension+"<prop><x:opaque xmlns:x='urn:fixture'/></prop></propfind>";
    assertThat(sendAs("PROPFIND",path,read,aliceAuth,"Depth","0").body())
        .containsSubsequence("before","extension","getetag","after");
    assertThat(sendAs("PROPFIND",path,read.replace("</propfind>","<propname/></propfind>"),
        aliceAuth,"Depth","0").statusCode()).isEqualTo(400);
    for(String selectors:List.of("<include><owner/></include>","<allprop/><propname/>",
        "<prop><displayname>value</displayname></prop>","<allprop/><include/><include/>")){
      var bad="<propfind xmlns='DAV:'>"+selectors+"</propfind>";
      assertThat(sendAs("PROPFIND",path,bad,aliceAuth,"Depth","0").statusCode()).as(selectors).isEqualTo(400);
    }
    for(String selectors:List.of("<include><owner/></include>"+extension+"<allprop/>",
        "<allprop/>"+extension+"<include><owner/></include>")){
      var query="<propfind xmlns='DAV:'>"+selectors+"</propfind>";
      var response=sendAs("PROPFIND",path,query,aliceAuth,"Depth","0");
      assertThat(response.statusCode()).isEqualTo(207);
      assertThat(response.body()).contains("displayname","owner","/principals/"+alice+"/");
    }
    assertThat(sendAs("PUT",path+"f","wrong",aliceAuth,"If","(Not <DAV:no-lock>)",
        "If","(Not <DAV:no-lock>)").statusCode()).isEqualTo(400);
    var alternative="</team/dav/missing/child> (<DAV:no-lock>) </team/dav/extensions/f> (Not <DAV:no-lock>)";
    assertThat(sendAs("PUT",path+"f","yes",aliceAuth,"If",alternative).statusCode()).isEqualTo(201);
  }

  // RFC 3744 §§3.1–3.12, 5.3–5.7. The oracle describes policy directly,
  // without asking the server's XML renderer or grant resolver for expectations.
  private static List<Element> davChildren(Element parent,String key){
    var list=new java.util.ArrayList<Element>();
    for(var child=parent.getFirstChild();child!=null;child=child.getNextSibling())
      if(child instanceof Element e && "DAV:".equals(e.getNamespaceURI())
          && (key==null||key.equals(e.getLocalName())))list.add(e);
    return list;
  }

  private static Element direct(Element parent,String key){
    var nodes=davChildren(parent,key);
    assertThat(nodes).as("DAV:"+key).hasSize(1);
    return nodes.getFirst();
  }

  private static String privilegeName(Element property){
    return direct(direct(property,"privilege"),null).getLocalName();
  }

  private static void verifyHierarchy(Element privileges,boolean collection){
    var top=direct(privileges,"supported-privilege");
    assertThat(privilegeName(top)).isEqualTo("all");
    var leaves=java.util.Set.of("write-content","write-properties","bind","unbind",
        "read-acl","read-current-user-privilege-set");
    var stack=new java.util.ArrayDeque<Element>();
    var names=new java.util.HashSet<String>();
    stack.push(top);
    while(!stack.isEmpty()){
      var item=stack.pop();
      String key=privilegeName(item);
      assertThat(names.add(key)).as("duplicate privilege %s",key).isTrue();
      var description=direct(item,"description");
      assertThat(description.getTextContent()).isNotBlank();
      assertThat(description.getAttributeNS(javax.xml.XMLConstants.XML_NS_URI,"lang")).isNotBlank();
      assertThat(davChildren(item,"abstract")).hasSize(leaves.contains(key)?1:0);
      var sub=davChildren(item,"supported-privilege");
      var expected=switch(key){
        case "all" -> collection?List.of("read","write","unlock","write-acl"):List.of("read","write","unlock");
        case "write" -> List.of("write-content","write-properties","bind","unbind");
        case "read" -> List.of("read-acl","read-current-user-privilege-set");
        default -> List.<String>of();
      };
      assertThat(sub.stream().map(FileTreeIT::privilegeName).toList())
          .as("children of %s on %s",key,collection?"folder":"file").containsExactlyInAnyOrderElementsOf(expected);
      stack.addAll(sub);
    }
  }

  @Test
  void writeAggregateIsCompleteAndOnlyConcreteGrantsAuthorizeWrites()throws Exception{
    assertThat(sendAs("MKCOL","/roles/","",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/roles/file","original",aliceAuth).statusCode()).isEqualTo(201);
    var id=jdbc.queryForObject("SELECT id FROM public.file_nodes WHERE owner_id=? AND name='roles'",UUID.class,alice);
    assertThat(shared("GET","/"+id+"/file","").statusCode()).isEqualTo(404);
    jdbc.update("UPDATE public.accounts SET administrator=true WHERE id=?",bob);
    assertThat(shared("GET","/"+id+"/file","").statusCode()).isEqualTo(404);
    assertThat(shared("ACL","/"+id+"/","<acl xmlns='DAV:'/>").statusCode()).isEqualTo(404);
    jdbc.update("UPDATE public.accounts SET administrator=false WHERE id=?",bob);
    var mount=grantFolder("roles",true);
    String ask="<propfind xmlns='DAV:'><prop><supported-privilege-set/><acl-restrictions/>"
        +"<acl/><inherited-acl-set/></prop></propfind>";
    for(String name:List.of("","file"))for(boolean recipient:List.of(true,false)){
      var response=recipient?shared("PROPFIND",mount+name,ask,"Depth","0")
          :sendAs("PROPFIND","/roles/"+name,ask,aliceAuth,"Depth","0");
      assertThat(response.statusCode()).isEqualTo(207);
      var body=org.busystack.dav.protocol.DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
      var properties=direct(direct(direct(body,"response"),"propstat"),"prop");
      verifyHierarchy(direct(properties,"supported-privilege-set"),name.isEmpty());
      direct(direct(properties,"acl-restrictions"),"grant-only");
      direct(direct(properties,"acl-restrictions"),"no-invert");
      var entries=davChildren(direct(properties,"acl"),"ace");
      assertThat(entries).hasSize(2);
      direct(entries.getFirst(),"protected");
      var inherited=davChildren(entries.getLast(),"inherited");
      assertThat(inherited).hasSize(name.isEmpty()?0:1);
      if(!name.isEmpty()){
        var parent=direct(inherited.getFirst(),"href").getTextContent();
        assertThat(parent).endsWith(recipient?"/team/api/v1/shares"+mount:"/team/dav/roles/");
        assertThat(direct(direct(properties,"inherited-acl-set"),"href").getTextContent()).isEqualTo(parent);
      }
    }
    for(String privilege:List.of("bind","unbind","write-content","write-properties","read-acl",
        "read-current-user-privilege-set")){
      var forbidden="<acl xmlns='DAV:'><ace><principal><href>/team/api/v1/principals/"+bob
          +"/</href></principal><grant><privilege><"+privilege+"/></privilege></grant></ace></acl>";
      var denied=sendAs("ACL","/roles/",forbidden,aliceAuth);
      assertThat(denied.statusCode()).isEqualTo(403);
      assertThat(denied.body()).contains("no-abstract");
    }
    assertThat(shared("ACL",mount,"<acl xmlns='DAV:'/>").body()).contains("need-privileges","write-acl");
    assertThat(shared("PUT",mount+"file","editor").statusCode()).isEqualTo(204);
    assertThat(shared("MKCOL",mount+"child/","").statusCode()).isEqualTo(201);
    assertThat(shared("PROPPATCH",mount+"file","<propertyupdate xmlns='DAV:'>"
        +"<set><prop><displayname>new name</displayname></prop></set></propertyupdate>").body()).contains("200 OK");
    assertThat(shared("DELETE",mount+"child/","").statusCode()).isEqualTo(204);
    grantFolder("roles",false);
    assertThat(shared("MKCOL",mount+"x/","").statusCode()).isEqualTo(403);
    assertThat(shared("DELETE",mount+"file","").statusCode()).isEqualTo(403);
    assertThat(sendAs("GET","/roles/file","",aliceAuth).body()).isEqualTo("editor");
  }

  @Autowired org.busystack.dav.security.DigestCredentials digestCredentials;

  @Test
  void independentDigestClientAndBasicSeeTheSameAuthorizedProperties()throws Exception{
    String path="/protected";
    var put=sendAs("PUT",path,"original",aliceAuth);
    assertThat(put.statusCode()).isEqualTo(201);
    var issued=digestCredentials.issue(alice,"independent HTTPS client",Instant.now().plusSeconds(3600));
    var ca=java.nio.file.Path.of(URI.create(org.busystack.dav.testing.TestTls.instance().keyStore()))
        .resolveSibling("ca.pem");
    var client=new ProcessBuilder("curl","-q","--config","-","--digest","--cacert",ca.toString(),
        "--silent","--max-time","25","-X","PROPFIND","-H","Depth: 0",
        "--write-out","\n%{http_code}","https://127.0.0.1:"+port+"/team/dav"+path).start();
    try(var input=client.getOutputStream()){
      input.write(("user = \""+issued.login()+":"+issued.secret()+"\"\n").getBytes(StandardCharsets.US_ASCII));
    }
    var result=new String(client.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
    assertThat(client.waitFor()).isZero();
    var basic=sendAs("PROPFIND",path,"",aliceAuth,"Depth","0");
    assertThat(basic.statusCode()).isEqualTo(207);
    assertThat(result).isEqualTo(basic.body()+"\n207");
    var bob=sendAs("PROPFIND",path,"",bobAuth,"Depth","0");
    assertThat(bob.statusCode()).isEqualTo(404);
    assertThat(bob.body()).doesNotContain(put.headers().firstValue("ETag").orElseThrow());
  }

  private static void verifyOptions(HttpResponse<String> result,boolean collection,String methods){
    assertThat(result.statusCode()).isEqualTo(200);
    var meta=result.headers();
    assertThat(meta.allValues("DAV")).hasSize(1);
    String expected="1,2,3,access-control,extended-mkcol"+(collection?",sync-collection":"");
    assertThat(meta.firstValue("DAV").orElseThrow().split(",\\s*"))
        .containsExactlyInAnyOrder(expected.split(","));
    assertThat(meta.allValues("Allow")).hasSize(1);
    assertThat(meta.firstValue("Allow").orElseThrow().split(",\\s*"))
        .containsExactlyInAnyOrder(methods.split(" "));
    if(methods.contains("SEARCH"))assertThat(meta.allValues("DASL")).containsExactly("<DAV:basicsearch>");
    else assertThat(meta.allValues("DASL")).isEmpty();
    assertThat(meta.firstValue("Cache-Control").orElseThrow()).contains("no-store");
  }

  @Test
  void optionsClassesAndMethodsAreExactPerResourceAndMount()throws Exception{
    assertThat(sendAs("MKCOL","/discover/","",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("MKCOL","/discover/folder/","",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/discover/file","abc",aliceAuth).statusCode()).isEqualTo(201);
    var mount=grantFolder("discover",true);
    String common="OPTIONS PROPFIND PROPPATCH REPORT SEARCH LOCK UNLOCK";
    String member=common+" DELETE COPY MOVE";
    String unmapped="OPTIONS PUT MKCOL LOCK";
    verifyOptions(sendAs("OPTIONS","/","",aliceAuth),true,common+" ACL");
    verifyOptions(sendAs("OPTIONS","/discover/","",aliceAuth),true,member+" ACL");
    verifyOptions(sendAs("OPTIONS","/discover/file","",aliceAuth),false,member+" GET HEAD PUT");
    verifyOptions(sendAs("OPTIONS","/discover/new","",aliceAuth),false,unmapped);
    verifyOptions(shared("OPTIONS",mount,""),true,common);
    verifyOptions(shared("OPTIONS",mount+"folder/",""),true,member);
    verifyOptions(shared("OPTIONS",mount+"file",""),false,member+" GET HEAD PUT");
    verifyOptions(shared("OPTIONS",mount+"new",""),false,unmapped);
    var properties=propertySet(shared("PROPFIND",mount,"","Depth","0"));
    assertThat(direct(properties,"displayname").getTextContent()).isEqualTo("discover");
    var principal=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team/api/v1/principals/"+alice+"/"))
        .header("Authorization",aliceAuth).method("OPTIONS",HttpRequest.BodyPublishers.noBody()).build();
    var options=http.send(principal,HttpResponse.BodyHandlers.ofString());
    assertThat(options.statusCode()).isEqualTo(200);
    assertThat(options.headers().allValues("DAV")).containsExactly("access-control");
    assertThat(options.headers().allValues("Allow")).containsExactly("OPTIONS, PROPFIND, REPORT");
    assertThat(sendAs("ACL","/discover/","<acl xmlns='DAV:'/>",aliceAuth).statusCode()).isEqualTo(200);
    var revoked=shared("OPTIONS",mount,"");
    assertThat(revoked.statusCode()).isEqualTo(404);
    assertThat(revoked.headers().allValues("DAV")).isEmpty();
  }

  @Test
  void optionsAndReportsRespectTargetKindsAndDownloadsUseASafeName()throws Exception{
    var file="/non-ascii-%E2%82%AC.exe";
    assertThat(sendAs("PUT",file,"payload",aliceAuth).statusCode()).isEqualTo(201);
    for(String method:List.of("GET","HEAD")){
      var result=sendAs(method,file,"",aliceAuth);
      assertThat(result.statusCode()).isEqualTo(200);
      assertThat(result.headers().firstValue("Content-Disposition")).contains("attachment; filename=\"download.bin\"");
    }
    for(String name:List.of("/",file,"/absent")){
      var result=sendAs("OPTIONS",name,"",aliceAuth);
      assertThat(result.statusCode()).isEqualTo(200);
      var dav=result.headers().firstValue("DAV").orElseThrow();
      assertThat(dav.contains("sync-collection")).isEqualTo(name.equals("/"));
      if(name.equals("/"))assertThat(dav).contains("access-control");
      if(name.equals("/absent"))assertThat(result.headers().firstValue("Allow").orElseThrow()).contains("MKCOL");
    }
    assertThat(sendAs("REPORT",file,"<sync-collection xmlns='DAV:'><sync-token/><sync-level>1</sync-level>"
        +"<prop><getetag/></prop></sync-collection>",aliceAuth).body()).contains("supported-report");
  }

  private static final String LOCK_INFO="<lockinfo xmlns='DAV:'><lockscope><exclusive/></lockscope>"
      +"<locktype><write/></locktype></lockinfo>";

  @Test
  void downgradeStillAllowsHolderUnlockWithValidConditionsOnly()throws Exception{
    assertThat(sendAs("MKCOL","/team/","",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/team/a","a",aliceAuth).statusCode()).isEqualTo(201);
    String mount=grantFolder("team",true);
    var held=shared("LOCK",mount+"a",LOCK_INFO);
    String token=held.headers().firstValue("Lock-Token").orElseThrow();
    grantFolder("team",false);
    assertThat(shared("PUT",mount+"a","new").statusCode()).isEqualTo(403);
    assertThat(shared("LOCK",mount+"a","","If","("+token+")").statusCode()).isEqualTo(403);
    assertThat(shared("UNLOCK",mount+"a","","Lock-Token","<urn:invalid>").statusCode()).isEqualTo(409);
    assertThat(shared("UNLOCK",mount+"a","","Lock-Token",token,"If","(<DAV:no-lock>)").statusCode()).isEqualTo(412);
    assertThat(shared("UNLOCK",mount+"a","","Lock-Token",token,"Lock-Token",token).statusCode()).isEqualTo(400);
    assertThat(shared("UNLOCK",mount+"a","","Lock-Token",token).statusCode()).isEqualTo(204);
    var owner=sendAs("LOCK","/team/",LOCK_INFO,aliceAuth).headers().firstValue("Lock-Token").orElseThrow();
    var denied=shared("UNLOCK",mount+"a","","Lock-Token",owner);
    assertThat(denied.statusCode()).isEqualTo(403);
    assertThat(denied.body()).contains("need-privileges","unlock");
    assertThat(sendAs("UNLOCK","/team/a","",aliceAuth,"Lock-Token",owner).statusCode()).isEqualTo(204);
    grantFolder("team",true);
    var second=shared("LOCK",mount+"a",LOCK_INFO).headers().firstValue("Lock-Token").orElseThrow();
    assertThat(sendAs("UNLOCK","/team/a","",aliceAuth,"Lock-Token",second).statusCode()).isEqualTo(204);
    var expired=shared("LOCK",mount+"a",LOCK_INFO).headers().firstValue("Lock-Token").orElseThrow();
    jdbc.update("UPDATE public.file_locks SET expires_at=now()-interval '1 second' WHERE holder=?",bob);
    assertThat(shared("UNLOCK",mount+"a","","Lock-Token",expired).statusCode()).isEqualTo(409);
    assertThat(shared("GET",mount+"a","").body()).isEqualTo("a");
  }

  @Test
  void aclGrantsAndEffectivePrivilegesAreConcreteOnOwnedAndMountedResources()throws Exception{
    assertThat(sendAs("MKCOL","/acl/","",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/acl/file","text",aliceAuth).statusCode()).isEqualTo(201);
    String mount=grantFolder("acl",true);
    var request="<propfind xmlns='DAV:'><prop><owner/><group/><supported-privilege-set/>"
        +"<current-user-privilege-set/><acl/><acl-restrictions/><inherited-acl-set/>"
        +"<principal-collection-set/><current-user-principal/><supported-report-set/></prop></propfind>";
    for(String name:List.of("","file"))for(boolean recipient:List.of(false,true)){
      var options=recipient?shared("OPTIONS",mount+name,""):sendAs("OPTIONS","/acl/"+name,"",aliceAuth);
      assertThat(options.headers().firstValue("DAV").orElseThrow()).contains("access-control");
      var response=recipient?shared("PROPFIND",mount+name,request,"Depth","0")
          :sendAs("PROPFIND","/acl/"+name,request,aliceAuth,"Depth","0");
      assertThat(response.statusCode()).isEqualTo(207);
      assertThat(response.body()).doesNotContain("404 Not Found").contains("acl-principal-prop-set",
          "principal-property-search","expand-property","principal-search-property-set");
      var root=org.busystack.dav.protocol.DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
      var group=root.getElementsByTagNameNS("DAV:","group");
      assertThat(group.getLength()).isOne();
      assertThat(group.item(0).hasChildNodes()).isFalse();
      var concrete=new java.util.HashSet<String>();
      var declared=root.getElementsByTagNameNS("DAV:","supported-privilege");
      for(int i=0;i<declared.getLength();i++){
        var privilege=(Element)declared.item(i);
        if(org.busystack.dav.protocol.DavXml.child(privilege,"DAV:","abstract")==null)
          concrete.add(privilege.getFirstChild().getFirstChild().getLocalName());
      }
      for(String field:List.of("acl","current-user-privilege-set")){
        var item=(Element)root.getElementsByTagNameNS("DAV:",field).item(0);
        var list=item.getElementsByTagNameNS("DAV:","privilege");
        var keys=new java.util.HashSet<String>();
        for(int i=0;i<list.getLength();i++)keys.add(list.item(i).getFirstChild().getLocalName());
        assertThat(concrete).containsAll(keys);
        assertThat(keys).contains("read","write");
        if(field.equals("acl"))assertThat(keys).contains("all");
        else if(recipient)assertThat(keys).doesNotContain("all","unlock","write-acl");
        else assertThat(keys).contains("all","unlock");
      }
    }
    var invalid="<acl xmlns='DAV:'><ace><principal><href>/team/api/v1/principals/"+bob
        +"/</href></principal><grant><privilege><bind/></privilege></grant></ace></acl>";
    assertThat(sendAs("ACL","/acl/",invalid,aliceAuth).body()).contains("no-abstract");
    assertThat(shared("PUT",mount+"file","updated").statusCode()).isEqualTo(204);
  }

  private void blocked(HttpResponse<String> response,String href,String status,String condition){
    assertThat(response.statusCode()).isEqualTo(207);
    assertThat(response.body()).doesNotContain("424 Failed Dependency","201 Created","204 No Content");
    var root=org.busystack.dav.protocol.DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
    var row=org.busystack.dav.protocol.DavXml.required(root,"DAV:","response");
    assertThat(org.busystack.dav.protocol.DavXml.required(row,"DAV:","href").getTextContent()).isEqualTo(href);
    assertThat(org.busystack.dav.protocol.DavXml.required(row,"DAV:","status").getTextContent())
        .startsWith("HTTP/1.1 "+status+" ");
    if(condition!=null)assertThat(row.getElementsByTagNameNS("DAV:",condition).getLength()).isOne();
  }

  @Test
  void recursiveTransferChecksSourceValidatorsOnEveryIncludedMember()throws Exception{
    String base="https://calendar.example/team/dav/";
    for(String path:List.of("/source","/source/sub","/destination")){
      var created=sendAs("MKCOL",path,"",aliceAuth);
      assertThat(created.statusCode()).isEqualTo(201);
      assertThat(created.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
      assertThat(created.headers().firstValue("Content-Location")).contains(base+path.substring(1)+"/");
    }
    String etag=sendAs("PUT","/source/sub/child","initial",aliceAuth)
        .headers().firstValue("ETag").orElseThrow();
    assertThat(sendAs("PUT","/destination/other","original",aliceAuth).statusCode()).isEqualTo(201);
    for(String method:List.of("COPY","MOVE")){
      var blocked=sendAs(method,"/source/","",aliceAuth,"Destination",base+"destination/","Depth","Infinity",
          "If-None-Match","W/"+etag,"Overwrite","t");
      blocked(blocked,base+"source/sub/child","412",null);
      assertThat(sendAs("GET","/source/sub/child","",aliceAuth).body()).isEqualTo("initial");
      assertThat(sendAs("GET","/destination/other","",aliceAuth).body()).isEqualTo("original");
      assertThat(sendAs(method,"/source/","",aliceAuth,"Destination",base+"destination/","Overwrite","f")
          .statusCode()).isEqualTo(412);
    }
    assertThat(sendAs("COPY","/source/","",aliceAuth,"Destination","/team/dav/shallow/",
        "Depth","0","If-None-Match",etag).statusCode()).isEqualTo(201);
    assertThat(sendAs("GET","/shallow/sub/child","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("OPTIONS","/missing/child","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("PROPFIND","/source/","",aliceAuth,"Depth","Infinity").body())
        .contains("propfind-finite-depth");
    assertThat(sendAs("DELETE","/source/","",aliceAuth,"Depth","Infinity").statusCode()).isEqualTo(204);
  }

  @Test
  void recursiveFailureNamesDeepestMemberAndRollsBackTheEntireTransfer()throws Exception{
    String base="https://calendar.example/team/dav/";
    for(String name:List.of("from","to")){
      assertThat(sendAs("MKCOL","/"+name+"/","",aliceAuth).statusCode()).isEqualTo(201);
      assertThat(sendAs("PUT","/"+name+"/file","data"+name,aliceAuth).statusCode()).isEqualTo(201);
    }
    assertThat(sendAs("DELETE","/from/","",aliceAuth,"Depth","infinity","Depth","0").statusCode()).isEqualTo(400);
    assertThat(sendAs("GET","/from/file","",aliceAuth).body()).isEqualTo("datafrom");
    for(String path:List.of("/to/file","/from/file")){
      String token=sendAs("LOCK",path,LOCK_INFO,aliceAuth).headers().firstValue("Lock-Token").orElseThrow();
      if(path.startsWith("/to"))blocked(sendAs("COPY","/from/","",aliceAuth,"Destination",base+"to/"),
          base+"to/file","423","lock-token-submitted");
      else blocked(sendAs("DELETE","/from/","",aliceAuth),base+"from/file","423","lock-token-submitted");
      blocked(sendAs("MOVE","/from/","",aliceAuth,"Destination",base+"to/"),base+path.substring(1),
          "423","lock-token-submitted");
      assertThat(sendAs("UNLOCK",path,"",aliceAuth,"Lock-Token",token).statusCode()).isEqualTo(204);
    }
    UUID parent=jdbc.queryForObject("SELECT id FROM public.file_nodes WHERE owner_id=? AND parent_id IS NULL",
        UUID.class,alice);
    for(int i=0;i<127;i++)parent=jdbc.queryForObject("""
        INSERT INTO public.file_nodes(owner_id,parent_id,folder,name) VALUES (?,?,true,'d') RETURNING id
        """,UUID.class,alice,parent);
    String deep=base+"d/".repeat(127)+"dir/";
    for(String method:List.of("COPY","MOVE")){
      blocked(sendAs(method,"/from/","",aliceAuth,"Destination",deep),deep+"file","403",null);
      assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_nodes WHERE parent_id=?",Integer.class,parent))
          .isZero();
    }
    jdbc.update("UPDATE public.file_quota SET quota=used WHERE owner_id=?",alice);
    blocked(sendAs("COPY","/from/","",aliceAuth,"Destination",base+"to/"),base+"to/file","507","quota-not-exceeded");
    assertThat(sendAs("GET","/to/file","",aliceAuth).body()).isEqualTo("datato");
    assertThat(sendAs("GET","/from/file","",aliceAuth).body()).isEqualTo("datafrom");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_changes WHERE parent_id IN "
        +"(SELECT id FROM public.file_nodes WHERE owner_id=?)",Integer.class,alice)).isEqualTo(4);
    assertThat(jdbc.queryForObject("SELECT used=14 AND reserved=0 FROM public.file_quota WHERE owner_id=?",
        Boolean.class,alice)).isTrue();
  }

  @Test
  void dateCannotResumeAReplacementOrRestorationInTheSameSecond()throws Exception{
    String path="/same-second";
    String tag=sendAs("PUT",path,"AAAABBBB",aliceAuth).headers().firstValue("ETag").orElseThrow();
    String restore="/history/"+tag.replace("\"","")+"/restore?href=/team/dav"+path;
    String second="2025-01-02 03:04:05";
    String stamp="UPDATE public.file_versions SET created_at=?::timestamptz WHERE owner_id=?";
    jdbc.update(stamp,second+".100+00",alice);
    var first=sendAs("GET",path,"",aliceAuth,"Range","bytes=0-3");
    assertThat(first.statusCode()).isEqualTo(206);
    assertThat(first.body()).isEqualTo("AAAA");
    String date=first.headers().firstValue("Last-Modified").orElseThrow();
    for(boolean restoring:List.of(false,true)){
      var change=restoring?retention("POST",restore):sendAs("PUT",path,"CCCCDDDD",aliceAuth);
      assertThat(change.statusCode()).isEqualTo(204);
      String current=change.headers().firstValue("ETag").orElseThrow();
      jdbc.update(stamp,second+".900+00",alice);
      for(String gate:List.of(date,"not-a-date","W/"+current,tag)){
        var read=sendAs("GET",path,"",aliceAuth,"Range","bytes=4-7","If-Range",gate);
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.headers().firstValue("Last-Modified")).contains(date);
        assertThat(read.headers().firstValue("Content-Range")).isEmpty();
        assertThat(read.headers().firstValue("ETag")).contains(current);
        assertThat(read.body()).isEqualTo(restoring?"AAAABBBB":"CCCCDDDD");
      }
      var resumed=sendAs("GET",path,"",aliceAuth,"Range","BYTES=4-99999999999999999999999","If-Range",current);
      assertThat(resumed.statusCode()).isEqualTo(206);
      assertThat(resumed.headers().firstValue("Content-Range")).contains("bytes 4-7/8");
      assertThat(resumed.body()).isEqualTo(restoring?"BBBB":"DDDD");
      assertThat(sendAs("GET",path,"",aliceAuth,"If-None-Match",current,"Range","bytes=8-").statusCode()).isEqualTo(304);
      assertThat(sendAs("GET",path,"",aliceAuth,"If-Range",date,"Range","bytes=8-").statusCode()).isEqualTo(200);
      assertThat(sendAs("GET",path,"",aliceAuth,"Range","items=1-2").statusCode()).isEqualTo(200);
      tag=current;
    }
  }
  private String grantFolder(String name,boolean writable)throws Exception{
    String grant="<acl xmlns='DAV:'><ace><principal><href>/team/api/v1/principals/"+bob
        +"/</href></principal><grant><privilege><read/></privilege>"
        +(writable?"<privilege><write/></privilege>":"")+"</grant></ace></acl>";
    assertThat(sendAs("ACL","/"+name+"/",grant,aliceAuth).statusCode()).isEqualTo(200);
    return "/"+jdbc.queryForObject("SELECT id FROM public.file_nodes WHERE owner_id=? AND name=?",
        UUID.class,alice,name)+"/";
  }

  @Test
  void streamedSharedPutRevalidatesTheWriterAfterStaging()throws Exception{
    assertThat(sendAs("MKCOL","/publication/","",aliceAuth).statusCode()).isEqualTo(201);
    var file="/publication/item";
    assertThat(sendAs("PUT",file,"first",aliceAuth).statusCode()).isEqualTo(201);
    var mount=grantFolder("publication",true);
    assertThat(shared("PUT",mount+"item","second").statusCode()).isEqualTo(204);
    var before=sendAs("GET",file,"",aliceAuth);
    String metadata="SELECT id,current_version,revision FROM public.file_nodes WHERE owner_id=? ORDER BY id";
    var state=jdbc.queryForList(metadata,alice);
    for(String race:List.of("policy","downgrade","revocation")){
      var pipe=new java.io.PipedInputStream();
      var put=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team/api/v1/shares"+mount+"item"))
          .header("Authorization",bobAuth).PUT(HttpRequest.BodyPublishers.ofInputStream(()->pipe)).build();
      CompletableFuture<HttpResponse<String>> pending;
      try(var output=new java.io.PipedOutputStream(pipe)){
        pending=http.sendAsync(put,HttpResponse.BodyHandlers.ofString());
        output.write("part".getBytes(StandardCharsets.UTF_8));
        output.flush();
        // The quota reservation proves authentication and the initial transaction completed.
        String reserved="SELECT reserved FROM public.file_quota WHERE owner_id=?";
        for(int i=0;i<200 && !pending.isDone() &&
            jdbc.queryForObject(reserved,Long.class,alice)!=4;i++)Thread.sleep(50);
        assertThat(jdbc.queryForObject(reserved,Long.class,alice)).as(race).isEqualTo(4);
        switch(race){
          case "policy" -> jdbc.update("""
              INSERT INTO public.external_identities(issuer,subject,account_id,source,last_verified_at)
              VALUES ('https://fixture.test',?,?,'LINKED',now()-interval '1 day')
              """,bob.toString(),bob);
          case "downgrade" -> grantFolder("publication",false);
          case "revocation" -> jdbc.update("UPDATE public.dav_credentials SET revoked_at=now() WHERE account_id=?",bob);
        }
        output.write(42);
      }
      var denied=pending.get(30,java.util.concurrent.TimeUnit.SECONDS);
      assertThat(denied.statusCode()).as(race).isEqualTo(403);
      if(race.equals("downgrade"))assertThat(denied.body()).contains("need-privileges","write");
      var after=sendAs("GET",file,"",aliceAuth);
      assertThat(after.body()).isEqualTo("second");
      assertThat(after.headers().firstValue("ETag")).isEqualTo(before.headers().firstValue("ETag"));
      assertThat(jdbc.queryForList(metadata,alice)).isEqualTo(state);
      assertThat(jdbc.queryForObject("SELECT used=11 AND reserved=0 FROM public.file_quota WHERE owner_id=?",
          Boolean.class,alice)).isTrue();
      assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_versions WHERE owner_id=?",
          Integer.class,alice)).isEqualTo(2);
      if(race.equals("policy"))jdbc.update("DELETE FROM public.external_identities WHERE account_id=?",bob);
      if(race.equals("downgrade"))grantFolder("publication",true);
    }
  }
  @org.junit.jupiter.api.io.TempDir static java.nio.file.Path files;
  @Container
  static final PostgreSQLContainer POSTGRES =
      org.busystack.dav.testing.LoopbackContainers.postgres();

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("busystack.files", () -> files.toString());
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("server.ssl.enabled", () -> true);
    registry.add(
        "server.ssl.key-store", () -> org.busystack.dav.testing.TestTls.instance().keyStore());
    registry.add(
        "server.ssl.key-store-password",
        () -> org.busystack.dav.testing.TestTls.instance().password());
  }

  @LocalServerPort int port;
  @Autowired AccountService accounts;
  @Autowired JdbcTemplate jdbc;
  @Autowired FileTree service;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
  UUID alice, bob;
  String aliceAuth, bobAuth, home;
  final HttpClient http =
      HttpClient.newBuilder()
          .sslContext(org.busystack.dav.testing.TestTls.instance().context())
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  @BeforeEach
  void prepare() {

    String suffix=UUID.randomUUID().toString().substring(0,8);
    alice = accounts.provision("alice"+suffix, "Alice & Calendar", "a secure Alice password", false);
    bob = accounts.provision("bob"+suffix, "Bob Tasks", "a secure Bob password", false);
    aliceAuth =
        basic(
            "alice"+suffix,
            accounts.issueDavCredential(alice, "client", Instant.now().plusSeconds(3600)).secret());
    bobAuth =
        basic(
            "bob"+suffix,
            accounts.issueDavCredential(bob, "client", Instant.now().plusSeconds(3600)).secret());
    home = "/";
  }

  private String basic(String user, String secret) {
    return "Basic "
        + Base64.getEncoder()
            .encodeToString((user + ":" + secret).getBytes(StandardCharsets.UTF_8));
  }

  private HttpRequest.Builder request(String path, String auth) {
    return HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/team/dav" + path))
        .header("Authorization", auth);
  }

  private HttpResponse<String> sendAs(
      String method, String path, String body, String auth, String... headers) throws Exception {
    var builder =
        request(path, auth)
            .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    if (headers.length > 0) builder.headers(headers);
    return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }
  private static Element responseXml(HttpResponse<String> response,int status)throws Exception{
    assertThat(response.statusCode()).as(response.request().method()).isEqualTo(status);
    assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/xml");
    var factory=javax.xml.parsers.DocumentBuilderFactory.newDefaultNSInstance();
    factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING,true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
    return factory.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(
        response.body().getBytes(StandardCharsets.UTF_8))).getDocumentElement();
  }

  private static Element propertySet(HttpResponse<String> response)throws Exception{
    var root=responseXml(response,207);
    var stat=direct(direct(root,"response"),"propstat");
    assertThat(direct(stat,"status").getTextContent()).isEqualTo("HTTP/1.1 200 OK");
    return direct(stat,"prop");
  }

  private static Element firstValue(Element wrapper,String ns,String key){
    var matches=wrapper.getElementsByTagNameNS(ns,key);
    assertThat(matches.getLength()).as(key).isOne();
    return (Element)matches.item(0);
  }

  private static final String VALUE="  Été 🍎 /  旅  ";
  private static final String MIXED="<x:label x:format='x:wide'>"+VALUE
      +"<x:part xml:lang=''>nested</x:part>  after  </x:label>";

  private static void verifyMixed(Element wrapper){
    var value=firstValue(wrapper,"urn:probe","label");
    assertThat(value.getFirstChild().getNodeValue()).isEqualTo(VALUE);
    assertThat(value.getLastChild().getNodeValue()).isEqualTo("  after  ");
    assertThat(value.getAttributeNS("urn:probe","format")).isEqualTo("x:wide");
    assertThat(value.lookupNamespaceURI("x")).isEqualTo("urn:probe");
    var part=firstValue(value,"urn:probe","part");
    assertThat(part.getTextContent()).isEqualTo("nested");
    assertThat(part.hasAttributeNS(javax.xml.XMLConstants.XML_NS_URI,"lang")).isTrue();
    assertThat(part.getAttributeNS(javax.xml.XMLConstants.XML_NS_URI,"lang")).isEmpty();
  }

  @Test
  void classThreePreservesPropertyInfosetsAndAllpropSelectionAcrossBindings()throws Exception{
    String base="https://calendar.example/team/dav/";
    var folder=sendAs("MKCOL","/tests","",aliceAuth);
    assertThat(folder.statusCode()).isEqualTo(201);
    assertThat(folder.headers().firstValue("Content-Location")).contains(base+"tests/");
    String path="/tests/%C3%A9%20and%20%26%20%2B";
    var first=sendAs("PUT",path,"initial",aliceAuth,"Content-Type","application/octet-stream");
    String etag=first.headers().firstValue("ETag").orElseThrow();
    var patch="<?xml version='1.0' encoding='UTF-16'?><propertyupdate xmlns='DAV:' xml:lang='fr' "
        +"xmlns:x='urn:probe' xml:space='default'><set><prop><x:label>old</x:label></prop></set>"
        +"<remove><prop><x:label/><x:absent/></prop></remove><set><prop>"+MIXED
        +"<displayname>visible</displayname></prop></set></propertyupdate>";
    var update=request(path,aliceAuth).header("Content-Type","text/xml;charset=UTF-16")
        .method("PROPPATCH",HttpRequest.BodyPublishers.ofString(patch,StandardCharsets.UTF_16)).build();
    var result=http.send(update,HttpResponse.BodyHandlers.ofString());
    var updated=propertySet(result);
    assertThat(updated.getElementsByTagNameNS("urn:probe","label").getLength()).isOne();
    var read=sendAs("GET",path,"",aliceAuth);
    assertThat(read.headers().firstValue("ETag")).contains(etag);
    assertThat(read.body()).isEqualTo("initial");
    var names=propertySet(sendAs("PROPFIND",path,"<propfind xmlns='DAV:'><propname/></propfind>",aliceAuth));
    assertThat(firstValue(names,"urn:probe","label").getTextContent()).isEmpty();
    assertThat(direct(names,"owner").getTextContent()).isEmpty();
    String query="<propfind xmlns='DAV:'><allprop/></propfind>";
    var expected=List.of("creationdate","displayname","getcontentlength","getcontenttype","getetag",
        "getlastmodified","lockdiscovery","resourcetype","supportedlock");
    for(String body:List.of("",query)){
      var values=propertySet(sendAs("PROPFIND",path,body,aliceAuth,"Depth","infinity"));
      assertThat(davChildren(values,null).stream().map(Element::getLocalName))
          .containsExactlyInAnyOrderElementsOf(expected);
      verifyMixed(values);
      assertThat(firstValue(values,"urn:probe","label").getAttributeNS(javax.xml.XMLConstants.XML_NS_URI,"lang"))
          .isEqualTo("fr");
      assertThat(direct(values,"getetag").getTextContent()).isEqualTo(etag);
      assertThat(direct(values,"getlastmodified").getTextContent())
          .isEqualTo(read.headers().firstValue("Last-Modified").orElseThrow())
          .matches("[A-Z][a-z]{2}, [0-9]{2} [A-Z][a-z]{2} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT");
      assertThat(direct(values,"displayname").getTextContent()).isEqualTo("visible");
      var scopes=davChildren(direct(values,"supportedlock"),"lockentry");
      assertThat(scopes.stream().map(e->direct(direct(e,"lockscope"),null).getLocalName()))
          .containsExactlyInAnyOrder("shared","exclusive");
      for(var scope:scopes)direct(direct(scope,"locktype"),"write");
    }
    var withOwner=query.replace("<allprop/>","<allprop/><include><owner/></include>");
    assertThat(direct(propertySet(sendAs("PROPFIND",path,withOwner,aliceAuth,"Depth","1")),"owner")
        .getTextContent()).endsWith("/principals/"+alice+"/");
    var subtree=responseXml(sendAs("PROPFIND","/tests/","",aliceAuth,"Depth","1"),207);
    assertThat(davChildren(subtree,"response").stream().map(e->direct(e,"href").getTextContent()))
        .containsExactlyInAnyOrder(base+"tests/",base+path.substring(1));
    for(String depth:List.of("0","infinity")){
      var to="/copied-"+depth+"/";
      assertThat(sendAs("COPY","/tests/","",aliceAuth,"Depth",depth,"Destination",base+to.substring(1))
          .statusCode()).isEqualTo(201);
      assertThat(sendAs("GET",to+path.substring(7),"",aliceAuth).statusCode()).isEqualTo(depth.equals("0")?404:200);
    }
    assertThat(sendAs("COPY",path,"",aliceAuth,"Destination","/team/dav/copied","Depth","1")
        .statusCode()).isEqualTo(201);
    assertThat(sendAs("MOVE","/copied","",aliceAuth,"Destination",base+"moved","Depth","0")
        .statusCode()).isEqualTo(201);
    verifyMixed(propertySet(sendAs("PROPFIND","/moved","",aliceAuth,"Depth","0")));
    assertThat(sendAs("PUT","/moved","replacement",aliceAuth).statusCode()).isEqualTo(204);
    verifyMixed(propertySet(sendAs("PROPFIND","/moved","",aliceAuth,"Depth","0")));
    assertThat(sendAs("GET",path,"",aliceAuth).body()).isEqualTo("initial");
    for(String invalid:List.of("relative","/team/dav/../bad","/team/dav/%2E/child",
        "https://other.example/team/dav/other","//other.example/team/dav/other","/team/dav/other?key=value")){
      assertThat(sendAs("COPY",path,"",aliceAuth,"Destination",invalid).statusCode()).isIn(400,403);
    }
    assertThat(sendAs("PROPFIND","/tests/","",aliceAuth,"Depth","infinity").body()).contains("propfind-finite-depth");
    assertThat(sendAs("PUT","/tests/","",aliceAuth).statusCode()).isEqualTo(405);
  }

  @Test
  void classThreeEmptyLocksPreserveOwnersAndOnlyExplicitRefreshChangesExpiry()throws Exception{
    var path="/empty";
    var info="<lockinfo xmlns='DAV:' xmlns:x='urn:probe' xml:lang='fr'><locktype><write/></locktype>"
        +"<lockscope><exclusive/></lockscope><owner>"+MIXED+"</owner></lockinfo>";
    var created=sendAs("LOCK",path,info,aliceAuth,"Timeout","Second-300","Depth","0");
    var discovery=direct(responseXml(created,201),"lockdiscovery");
    var locked=direct(discovery,"activelock");
    var holder=direct(locked,"owner");
    verifyMixed(holder);
    assertThat(holder.getAttributeNS(javax.xml.XMLConstants.XML_NS_URI,"lang")).isEqualTo("fr");
    String root="https://calendar.example/team/dav/empty";
    assertThat(direct(direct(locked,"lockroot"),"href").getTextContent()).isEqualTo(root);
    var token=direct(direct(locked,"locktoken"),"href").getTextContent();
    assertThat(created.headers().firstValue("Lock-Token")).contains("<"+token+">");
    var sql="SELECT expires_at FROM public.file_locks WHERE holder=?";
    var expiry=jdbc.queryForObject(sql,java.sql.Timestamp.class,alice);
    assertThat(sendAs("GET",path,"",aliceAuth).body()).isEmpty();
    var value=propertySet(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0"));
    verifyMixed(direct(value,"lockdiscovery"));
    assertThat(direct(value,"getcontentlength").getTextContent()).isEqualTo("0");
    assertThat(direct(value,"resourcetype").getChildNodes().getLength()).isZero();
    assertThat(sendAs("MKCOL",path,"",aliceAuth,"If","(<"+token+">)").statusCode()).isEqualTo(405);
    assertThat(sendAs("LOCK",path,"",aliceAuth).statusCode()).isEqualTo(400);
    assertThat(sendAs("LOCK","/never","",aliceAuth).statusCode()).isEqualTo(400);
    assertThat(sendAs("GET","/never","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(jdbc.queryForObject(sql,java.sql.Timestamp.class,alice)).isEqualTo(expiry);
    var refresh=sendAs("LOCK",path,"",aliceAuth,"If","(<"+token+">)","Timeout","Second-600");
    verifyMixed(responseXml(refresh,200));
    assertThat(refresh.headers().firstValue("Lock-Token")).isEmpty();
    assertThat(jdbc.queryForObject(sql,java.sql.Timestamp.class,alice)).isAfter(expiry);
    assertThat(sendAs("UNLOCK",path,"",aliceAuth,"Lock-Token","<"+token+">").statusCode()).isEqualTo(204);
    var unlocked=sendAs("GET",path,"",aliceAuth);
    assertThat(unlocked.statusCode()).isEqualTo(200);
    assertThat(unlocked.body()).isEmpty();
    assertThat(sendAs("OPTIONS",path,"",aliceAuth,"If","(<"+token+">)").statusCode()).isEqualTo(412);
  }

  @Test
  void classThreeLocksFollowScopesAndTruncatedSearchNeverDuplicatesArbiter()throws Exception{
    var file="/source";
    assertThat(sendAs("PUT",file,"x",aliceAuth).statusCode()).isEqualTo(201);
    var source=sendAs("LOCK",file,LOCK_INFO,aliceAuth).headers().firstValue("Lock-Token").orElseThrow();
    assertThat(sendAs("COPY",file,"",aliceAuth,"Destination","/team/dav/temporary").statusCode()).isEqualTo(201);
    assertThat(sendAs("DELETE","/temporary","",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(sendAs("MKCOL","/a/","",aliceAuth).statusCode()).isEqualTo(201);
    var target=sendAs("LOCK","/a/",LOCK_INFO,aliceAuth).headers().firstValue("Lock-Token").orElseThrow();
    String folded="</team/dav/source> ("+source+") </team/dav/a/> ("+target+")";
    assertThat(sendAs("MOVE",file,"",aliceAuth,"Destination","/team/dav/a/item","If",folded)
        .statusCode()).isEqualTo(201);
    var prop=propertySet(sendAs("PROPFIND","/a/item","",aliceAuth,"Depth","0"));
    var discovery=direct(direct(prop,"lockdiscovery"),"activelock");
    assertThat("<"+direct(direct(discovery,"locktoken"),"href").getTextContent()+">").isEqualTo(target);
    assertThat(sendAs("PUT","/a/item","ignored",aliceAuth,"If","("+source+")").statusCode()).isEqualTo(412);
    assertThat(sendAs("PUT","/a/item","new",aliceAuth,"If","("+target+")").statusCode()).isEqualTo(204);
    assertThat(sendAs("UNLOCK","/a/item","",aliceAuth,"Lock-Token",target).statusCode()).isEqualTo(204);
    var query="<searchrequest xmlns='DAV:'><basicsearch><select><prop><displayname/></prop></select>"
        +"<from><scope><href/><depth>1</depth></scope></from><orderby><order><prop><displayname/></prop>"
        +"</order></orderby><limit><nresults>1</nresults></limit></basicsearch></searchrequest>";
    var result=responseXml(sendAs("SEARCH","/a/",query,aliceAuth),207);
    var responses=davChildren(result,"response");
    assertThat(responses).hasSize(2);
    assertThat(direct(responses.getFirst(),"href").getTextContent()).endsWith("/a/item");
    assertThat(direct(responses.getLast(),"href").getTextContent()).endsWith("/a/");
    assertThat(direct(responses.getLast(),"status").getTextContent()).contains("507");
  }

  @Test
  void unhandledBodiesNeverMutateTheNamespaceAndAuthorizationPrecedesConditions()throws Exception{
    assertThat(sendAs("MKCOL","/docs/","",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/docs/item","old",aliceAuth).statusCode()).isEqualTo(201);
    var mount=grantFolder("docs",false);
    assertThat(sendAs("PUT","/docs/item","partial",aliceAuth,"Content-Range","bytes 0-6/8")
        .statusCode()).isEqualTo(400);
    assertThat(sendAs("PUT","/docs/new","partial",aliceAuth,"Content-Range","bytes 0-6/8")
        .statusCode()).isEqualTo(400);
    assertThat(sendAs("GET","/docs/new","",aliceAuth).statusCode()).isEqualTo(404);
    for(var method:List.of("GET","HEAD","OPTIONS","COPY","MOVE","DELETE","UNLOCK")){
      assertThat(sendAs(method,"/docs/item","unexpected",aliceAuth,"Destination","/team/dav/copy")
          .statusCode()).as(method).isEqualTo(415);
      var chunk=request("/docs/item",aliceAuth).method(method,HttpRequest.BodyPublishers.ofInputStream(
          ()->new java.io.ByteArrayInputStream(new byte[]{42}))).header("Destination","/team/dav/copy").build();
      assertThat(http.send(chunk,HttpResponse.BodyHandlers.discarding()).statusCode()).as("streamed "+method)
          .isEqualTo(415);
    }
    for(var method:List.of("DELETE","PUT","LOCK","PROPPATCH","ACL")){
      var result=shared(method,mount+"item","","If-Match","\"stale\"","If","(<DAV:no-lock>)");
      assertThat(result.statusCode()).as(method).isEqualTo(403);
      assertThat(result.body()).contains("need-privileges");
    }
    assertThat(sendAs("GET","/docs/item","",aliceAuth).body()).isEqualTo("old");
    assertThat(sendAs("GET","/copy","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("DELETE","/docs/","",aliceAuth).statusCode()).isEqualTo(204);
    for(var method:List.of("GET","HEAD","DELETE","PROPFIND"))
      assertThat(sendAs(method,"/docs/item","",aliceAuth,"Depth","0","If-Match","\"gone\"")
          .statusCode()).as(method).isEqualTo(404);
    assertThat(sendAs("PUT","/docs/item","ignored",aliceAuth).statusCode()).isEqualTo(409);
    assertThat(shared("GET",mount+"item","","If","(<DAV:no-lock>)").statusCode()).isEqualTo(404);
  }

  @Test
  void typedXmlRequestsRejectMixedProtocolTextAndHonorCharsetAndExtensions()throws Exception{
    var path="/typed";
    String media="text/plain;charset=UTF-8";
    assertThat(sendAs("PUT",path,"abc",aliceAuth,"Content-Type",media).statusCode()).isEqualTo(201);
    assertThat(sendAs("GET",path,"",aliceAuth).headers().firstValue("Content-Type")).contains(media);
    assertThat(sendAs("PROPFIND",path,"<propfind xmlns='DAV:'><prop><getcontenttype/></prop></propfind>",
        aliceAuth,"Depth","0").body()).contains(">"+media+"<");
    var malformed="<set><prop><displayname>wrong<x xmlns='urn:tag'/></displayname></prop></set>";
    assertThat(sendAs("PROPPATCH",path,"<propertyupdate xmlns='DAV:'>"+malformed+"</propertyupdate>",
        aliceAuth).statusCode()).isEqualTo(400);
    assertThat(sendAs("MKCOL","/never/","<mkcol xmlns='DAV:'>"+malformed+"</mkcol>",
        aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(400);
    assertThat(sendAs("PROPFIND","/never/","",aliceAuth,"Depth","0").statusCode()).isEqualTo(404);
    var coded=sendAs("PUT",path,"compressed",aliceAuth,"Content-Encoding","gzip");
    assertThat(coded.statusCode()).isEqualTo(415);
    assertThat(coded.headers().firstValue("Accept-Encoding")).contains("identity");
    assertThat(sendAs("GET",path,"",aliceAuth).body()).isEqualTo("abc");
    var session=upload("encoded",3);
    assertThat(api("PATCH",session,"xyz","Upload-Offset","0","Content-Encoding","gzip")
        .statusCode()).isEqualTo(415);
    assertThat(api("HEAD",session,"").headers().firstValue("Upload-Offset")).contains("0");
    assertThat(api("DELETE",session,"").statusCode()).isEqualTo(204);
    for(String bad:List.of("text<allprop/>","<prop>text<getetag/></prop>",
        "<allprop>text</allprop>","<propname>text</propname>",
        "<allprop/><include><owner>value</owner></include>")){
      var body="<propfind xmlns='DAV:'>"+bad+"</propfind>";
      assertThat(sendAs("PROPFIND",path,body,aliceAuth,"Depth","0").statusCode()).as(bad).isEqualTo(400);
    }
    var patch="<propertyupdate xmlns='DAV:'><set><prop><displayname>été</displayname></prop></set></propertyupdate>";
    var encoded=request(path,aliceAuth).header("Content-Type","application/xml;charset=ISO-8859-1")
        .method("PROPPATCH",HttpRequest.BodyPublishers.ofString(patch,StandardCharsets.ISO_8859_1)).build();
    assertThat(http.send(encoded,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(207);
    assertThat(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0").body()).contains("été");
    for(String method:List.of("PROPPATCH","PROPFIND","LOCK","ACL","REPORT"))
      assertThat(sendAs(method,path,patch,aliceAuth,"Depth","0","Content-Type","text/plain")
          .statusCode()).as(method).isEqualTo(415);
    for(String part:List.of("<lockinfo xmlns='DAV:'>","<lockscope>","<locktype>"))
      assertThat(sendAs("LOCK",path,LOCK_INFO.replace(part,part+"text"),aliceAuth)
          .statusCode()).as(part).isEqualTo(400);
    String extension="<ignored xmlns='urn:ext'><shared xmlns='DAV:'/></ignored>";
    var grant=sendAs("LOCK",path,LOCK_INFO.replace("<exclusive/>",extension+"<exclusive/>"),aliceAuth);
    assertThat(grant.statusCode()).isEqualTo(200);
    var refresh=sendAs("LOCK",path,"",aliceAuth,"If","(<urn:uuid:"+UUID.randomUUID()+">)");
    assertThat(refresh.statusCode()).isEqualTo(412);
    assertThat(refresh.body()).contains("lock-token-matches-request-uri");
  }

  @Test
  void byteRangesAcceptOptionalWhitespaceAndHandleEmptySuffixes()throws Exception{
    assertThat(sendAs("PUT","/range","0123456789",aliceAuth).statusCode()).isEqualTo(201);
    for(String ows:List.of(" ","\t","  \t ")){
      var selected=sendAs("GET","/range","",aliceAuth,"Range","bytes="+ows+"2-5");
      assertThat(selected.statusCode()).isEqualTo(206);
      assertThat(selected.body()).isEqualTo("2345");
      assertThat(selected.headers().firstValue("Content-Range")).contains("bytes 2-5/10");
    }
    assertThat(sendAs("PUT","/empty","",aliceAuth).statusCode()).isEqualTo(201);
    for(String valid:List.of("bytes= -1","bytes=-999999999999999999999")){
      var empty=sendAs("GET","/empty","",aliceAuth,"Range",valid);
      assertThat(empty.statusCode()).isEqualTo(200);
      assertThat(empty.body()).isEmpty();
      assertThat(empty.headers().firstValue("Content-Range")).isEmpty();
      assertThat(empty.headers().firstValue("Content-Length")).contains("0");
    }
    for(String invalid:List.of("bytes= 0-","bytes=-0")){
      var rejected=sendAs("GET","/empty","",aliceAuth,"Range",invalid);
      assertThat(rejected.statusCode()).isEqualTo(416);
      assertThat(rejected.headers().firstValue("Content-Range")).contains("bytes */0");
    }
  }

  @Test
  void streamConditionLockAndRetainedQuota() throws Exception {
    String folder="/documents/", file=folder+"a%20file";
    assertThat(sendAs("MKCOL",folder,"",aliceAuth).statusCode()).isEqualTo(201);
    var created=sendAs("PUT",file,"0123456789",aliceAuth,"If-None-Match","*");
    assertThat(created.statusCode()).isEqualTo(201);
    String tag=created.headers().firstValue("ETag").orElseThrow();
    assertThat(sendAs("GET",file,"",aliceAuth).body()).isEqualTo("0123456789");
    var range=sendAs("GET",file,"",aliceAuth,"Range","bytes=2-5","If-Range",tag);
    assertThat(range.statusCode()).isEqualTo(206);
    assertThat(range.body()).isEqualTo("2345");
    assertThat(sendAs("GET",file,"",aliceAuth,"Range","bytes=-3").body()).isEqualTo("789");
    assertThat(sendAs("GET",file,"",aliceAuth,"Range","bytes=4294967296-").statusCode()).isEqualTo(416);
    assertThat(sendAs("GET",file,"",aliceAuth,"Range","bytes=2-5","If-Range","\"old\"").statusCode()).isEqualTo(200);
    assertThat(sendAs("PUT",file,"stale",aliceAuth,"If-Match","\"old\"").statusCode()).isEqualTo(412);
    assertThat(sendAs("GET",folder,"",bobAuth).statusCode()).isEqualTo(404);
    var lock=sendAs("LOCK",file,"<D:lockinfo xmlns:D='DAV:'><D:lockscope><D:exclusive/></D:lockscope>"
        +"<D:locktype><D:write/></D:locktype></D:lockinfo>",aliceAuth);
    assertThat(lock.statusCode()).isEqualTo(200);
    var token=lock.headers().firstValue("Lock-Token").orElseThrow();
    assertThat(sendAs("PUT",file,"rejected",aliceAuth).statusCode()).isEqualTo(423);
    assertThat(sendAs("PUT",file,"new",aliceAuth,"If","("+token+")","If-Match",tag).statusCode()).isEqualTo(204);
    assertThat(sendAs("UNLOCK",file,"",aliceAuth,"Lock-Token",token).statusCode()).isEqualTo(204);
    var directory=sendAs("PROPFIND",folder,"",aliceAuth,"Depth","1");
    assertThat(directory.statusCode()).isEqualTo(207);
    assertThat(directory.body()).contains("a%20file");
    assertThat(sendAs("DELETE",file,"",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(sendAs("GET",file,"",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(jdbc.queryForObject("SELECT used FROM public.file_quota WHERE owner_id=?",Long.class,alice)).isEqualTo(13);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_versions WHERE owner_id=?",Integer.class,alice)).isEqualTo(2);
  }
  private Instant created(String path) throws Exception {
    String body="<propfind xmlns='DAV:'><prop><creationdate/></prop></propfind>";
    var response=sendAs("PROPFIND",path,body,aliceAuth,"Depth","0");
    assertThat(response.statusCode()).isEqualTo(207);
    var xml=org.busystack.dav.protocol.DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
    return Instant.parse(xml.getElementsByTagNameNS("DAV:","creationdate").item(0).getTextContent());
  }

  @Test
  void creationTimeFollowsIdentityAcrossWritesMovesCopiesSearchAndSync() throws Exception {
    String base="https://calendar.example/team/dav/stamps/";
    assertThat(sendAs("MKCOL","/stamps/","",aliceAuth).statusCode()).isEqualTo(201);
    var directory=created("/stamps/");
    assertThat(sendAs("PUT","/stamps/a","one",aliceAuth).statusCode()).isEqualTo(201);
    var original=created("/stamps/a");
    assertThat(original).isAfterOrEqualTo(directory);
    assertThat(sendAs("PUT","/stamps/a","two",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(sendAs("MOVE","/stamps/a","",aliceAuth,"Destination",base+"b").statusCode()).isEqualTo(201);
    assertThat(created("/stamps/b")).isEqualTo(original);
    assertThat(sendAs("COPY","/stamps/b","",aliceAuth,"Destination",base+"c").statusCode()).isEqualTo(201);
    var copy=created("/stamps/c");
    assertThat(copy).isAfter(original);
    assertThat(created("/stamps/")).isEqualTo(directory);
    var patch="<propertyupdate xmlns='DAV:'><set><prop><creationdate>2000-01-01T00:00:00Z"
        +"</creationdate></prop></set></propertyupdate>";
    assertThat(sendAs("PROPPATCH","/stamps/b",patch,aliceAuth).body()).contains("403 Forbidden");
    String report="<sync-collection xmlns='DAV:'><sync-token/><sync-level>1</sync-level>"
        +"<prop><creationdate/></prop></sync-collection>";
    var snapshot=sendAs("REPORT","/stamps/",report,aliceAuth,"Depth","0");
    assertThat(snapshot.statusCode()).isEqualTo(207);
    assertThat(snapshot.body()).containsSubsequence("/stamps/b",original.toString(),"/stamps/c",copy.toString());
    var prop="<prop><creationdate/></prop>";
    var query="<searchrequest xmlns='DAV:'><basicsearch><select>"+prop+"</select>"
        +"<from><scope><href/><depth>1</depth></scope></from><where><and>"
        +"<is-defined>"+prop+"</is-defined><gte>"+prop+"<literal>"+original+"</literal></gte>"
        +"</and></where><orderby><order>"+prop+"<descending/></order></orderby></basicsearch></searchrequest>";
    var matches=sendAs("SEARCH","/stamps/",query,aliceAuth);
    assertThat(matches.statusCode()).isEqualTo(207);
    assertThat(matches.body()).containsSubsequence("/stamps/c",copy.toString(),"/stamps/b",original.toString());
    // A V7 node has no creation time. Neither a version nor the migration clock supplies it.
    assertThat(jdbc.update("UPDATE public.file_nodes SET born_at=NULL WHERE owner_id=? AND name='c'",alice))
        .isOne();
    var missing=sendAs("PROPFIND","/stamps/c","<propfind xmlns='DAV:'>"+prop+"</propfind>",
        aliceAuth,"Depth","0");
    assertThat(missing.body()).contains("404 Not Found");
    assertThat(sendAs("SEARCH","/stamps/",query.replace("<gte>"+prop+"<literal>"+original
        +"</literal></gte>",""),aliceAuth).body()).contains("/stamps/b").doesNotContain("/stamps/c");
  }

  @Test
  void copyMoveAndUnmappedLockRespectNamespaceAndQuota() throws Exception {
    var base="https://calendar.example/team/dav";
    var info="<lockinfo xmlns='DAV:'><lockscope><exclusive/></lockscope>"
        +"<locktype><write/></locktype></lockinfo>";
    assertThat(sendAs("MKCOL","/first/","",aliceAuth).statusCode()).isEqualTo(201);
    var initial=sendAs("LOCK","/first/new",info,aliceAuth,"If-None-Match","*");
    assertThat(initial.statusCode()).isEqualTo(201);
    var lock=initial.headers().firstValue("Lock-Token").orElseThrow();
    assertThat(sendAs("GET","/first/new","",aliceAuth).body()).isEmpty();
    assertThat(sendAs("PUT","/first/new","content",aliceAuth).statusCode()).isEqualTo(423);
    assertThat(sendAs("PUT","/first/new","content",aliceAuth,"If","("+lock+")").statusCode()).isEqualTo(204);
    assertThat(sendAs("COPY","/first/","",aliceAuth,"Destination",base+"/first/cycle/")
        .statusCode()).isEqualTo(403);
    assertThat(sendAs("COPY","/first/","",aliceAuth,"Destination",base+"/other/")
        .statusCode()).isEqualTo(201);
    assertThat(sendAs("GET","/other/new","",aliceAuth).body()).isEqualTo("content");
    assertThat(sendAs("MOVE","/other/new","",aliceAuth,"Destination",base+"/first/new","Overwrite","F")
        .statusCode()).isEqualTo(412);
    assertThat(sendAs("MOVE","/other/new","",aliceAuth,"Destination",base+"/first/new")
        .statusCode()).isEqualTo(423);
    assertThat(sendAs("MOVE","/other/new","",aliceAuth,"Destination",base+"/first/new",
        "If","<"+base+"/first/new> ("+lock+")").statusCode()).isEqualTo(204);
    assertThat(sendAs("GET","/other/new","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(sendAs("GET","/first/new","",aliceAuth).body()).isEqualTo("content");
    assertThat(jdbc.queryForObject("SELECT used FROM public.file_quota WHERE owner_id=?",Long.class,alice)).isEqualTo(14);
    assertThat(sendAs("LOCK","/first/",info,aliceAuth).statusCode()).isEqualTo(200);
    var discovery=sendAs("PROPFIND","/first/new","<propfind xmlns='DAV:'><prop><lockdiscovery/>"
        +"</prop></propfind>",aliceAuth,"Depth","0");
    assertThat(discovery.body()).contains(base+"/first/</");
    assertThat(sendAs("DELETE","/first/new","",aliceAuth).statusCode()).isEqualTo(423);
  }

  @Test
  void streamAcrossSignedIntegerBoundaryAndVerifyFullRepresentation() throws Exception {
    long start=System.nanoTime();
    long offset=2147483671L;
    byte[] tail="past the signed integer boundary".getBytes(StandardCharsets.UTF_8);
    long length=offset+tail.length;
    assertThat(Runtime.getRuntime().maxMemory()).isLessThan(length);
    var input=files.resolve("source.bin");
    try(var channel=java.nio.channels.FileChannel.open(input,
        java.nio.file.StandardOpenOption.CREATE_NEW,java.nio.file.StandardOpenOption.WRITE)){
      channel.position(offset);
      var data=java.nio.ByteBuffer.wrap(tail);
      while(data.hasRemaining())channel.write(data);
    }
    var put=http.send(request("/large",aliceAuth).PUT(HttpRequest.BodyPublishers.ofFile(input))
        .build(),HttpResponse.BodyHandlers.discarding());
    assertThat(put.statusCode()).isEqualTo(201);
    long uploaded=System.nanoTime();
    var part=sendAs("GET","/large","",aliceAuth,"Range","bytes="+offset+"-");
    assertThat(part.statusCode()).isEqualTo(206);
    assertThat(part.body().getBytes(StandardCharsets.UTF_8)).isEqualTo(tail);
    var get=http.send(request("/large",aliceAuth).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
    assertThat(get.statusCode()).isEqualTo(200);
    assertThat(get.headers().firstValueAsLong("Content-Length").orElseThrow()).isEqualTo(length);
    var actual=java.security.MessageDigest.getInstance("SHA-256");
    try(var data=new java.security.DigestInputStream(get.body(),actual)){
      assertThat(data.transferTo(java.io.OutputStream.nullOutputStream())).isEqualTo(length);
    }
    long downloaded=System.nanoTime();
    var expected=java.security.MessageDigest.getInstance("SHA-256");
    try(var data=new java.security.DigestInputStream(java.nio.file.Files.newInputStream(input),expected)){
      data.transferTo(java.io.OutputStream.nullOutputStream());
    }
    assertThat(actual.digest()).isEqualTo(expected.digest());
    java.nio.file.Files.delete(input);
    System.out.printf(java.util.Locale.ROOT,"HTTPS transfer %s bytes=%d maxHeap=%d uploadMillis=%d downloadMillis=%d%n",
        getClass().getSimpleName(),length,Runtime.getRuntime().maxMemory(),(uploaded-start)/1000000,
        (downloaded-uploaded)/1000000);
  }
  private HttpResponse<String> api(String method,String path,String data,String... headers)throws Exception{
    var builder=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team/api/v1/uploads"+path))
        .header("Authorization",aliceAuth)
        .method(method,HttpRequest.BodyPublishers.ofString(data));
    if(!method.equals("OPTIONS"))builder.header("Tus-Resumable","1.0.0");
    if(method.equals("PATCH"))builder.header("Content-Type","application/offset+octet-stream");
    if(headers.length>0)builder.headers(headers);
    return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
  }

  private String upload(String target,long length)throws Exception{
    var response=api("POST","","","Upload-Length",Long.toString(length),"Upload-Metadata","target "+
        Base64.getEncoder().encodeToString(("/team/dav/"+target).getBytes(StandardCharsets.US_ASCII)));
    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(response.headers().firstValue("Upload-Expires")).isPresent();
    var location=response.headers().firstValue("Location").orElseThrow();
    assertThat(location).startsWith("https://calendar.example/team/api/v1/uploads/");
    return location.substring(location.lastIndexOf('/'));
  }

  @Autowired Uploads uploads;

  @Test
  void competingBindingsAndRestorationFenceInterruptedPuts()throws Exception{
    String reserved="SELECT reserved FROM public.file_quota WHERE owner_id=?";
    String state="SELECT id,current_version,revision,name,deleted_at FROM public.file_nodes WHERE owner_id=? ORDER BY id";
    assertThat(sendAs("PUT","/source","copy",aliceAuth).statusCode()).isEqualTo(201);
    for(String race:List.of("move","copy","delete","restore")){
      var file="/"+race;
      var initial=sendAs("PUT",file,"original",aliceAuth);
      String first=initial.headers().firstValue("ETag").orElseThrow().replace("\"","");
      assertThat(sendAs("PUT",file,"current",aliceAuth).statusCode()).isEqualTo(204);
      var pipe=new java.io.PipedInputStream();
      var request=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team/dav"+file))
          .header("Authorization",aliceAuth).PUT(HttpRequest.BodyPublishers.ofInputStream(()->pipe)).build();
      CompletableFuture<HttpResponse<String>> pending;
      List<java.util.Map<String,Object>> expected;
      long charged;
      try(var output=new java.io.PipedOutputStream(pipe)){
        pending=http.sendAsync(request,HttpResponse.BodyHandlers.ofString());
        output.write("part".getBytes(StandardCharsets.UTF_8));
        output.flush();
        for(int i=0;i<400&&!pending.isDone()&&jdbc.queryForObject(reserved,Long.class,alice)!=4;i++)
          Thread.sleep(50);
        assertThat(jdbc.queryForObject(reserved,Long.class,alice)).as(race).isEqualTo(4);
        switch(race){
          case "move" -> assertThat(sendAs("MOVE",file,"",aliceAuth,"Destination","/team/dav/moved")
              .statusCode()).isEqualTo(201);
          case "copy" -> assertThat(sendAs("COPY","/source","",aliceAuth,"Destination","/team/dav"+file)
              .statusCode()).isEqualTo(204);
          case "delete" -> assertThat(sendAs("DELETE",file,"",aliceAuth).statusCode()).isEqualTo(204);
          case "restore" -> assertThat(retention("POST","/history/"+first+"/restore?href=/team/dav"+file)
              .statusCode()).isEqualTo(204);
        }
        expected=jdbc.queryForList(state,alice);
        charged=jdbc.queryForObject("SELECT used FROM public.file_quota WHERE owner_id=?",Long.class,alice);
        output.write(42);
      }
      assertThat(pending.get(45,java.util.concurrent.TimeUnit.SECONDS).statusCode()).as(race).isEqualTo(409);
      assertThat(jdbc.queryForList(state,alice)).isEqualTo(expected);
      assertThat(jdbc.queryForObject("SELECT used=? AND reserved=0 FROM public.file_quota WHERE owner_id=?",
          Boolean.class,charged,alice)).isTrue();
      var view=sendAs("GET",file,"",aliceAuth);
      switch(race){
        case "move","delete" -> assertThat(view.statusCode()).isEqualTo(404);
        case "copy" -> assertThat(view.body()).isEqualTo("copy");
        case "restore" -> assertThat(view.body()).isEqualTo("original");
      }
      assertThat(sendAs("GET","/moved","",aliceAuth).body()).isEqualTo("current");
    }
  }

  @Test
  void damagedSegmentsCannotPublishOrReleaseAnotherReservation()throws Exception{
    var old=sendAs("PUT","/assembled","prior",aliceAuth);
    var untouched=upload("untouched",9);
    var session=upload("assembled",6);
    assertThat(api("PATCH",session,"abc","Upload-Offset","0").statusCode()).isEqualTo(204);
    assertThat(api("PATCH",session,"def","Upload-Offset","3").statusCode()).isEqualTo(204);
    UUID key=jdbc.queryForObject("SELECT object_id FROM public.file_segments WHERE upload_id=? AND start_at=3",
        UUID.class,UUID.fromString(session.substring(1)));
    for(String fault:List.of("missing","d","deg","defg")){
      storage.remove(key);
      if(!fault.equals("missing"))
        storage.write(key,new java.io.ByteArrayInputStream(fault.getBytes(StandardCharsets.US_ASCII)),fault.length());
      var publication=api("POST",session+"/publish","");
      assertThat(publication.statusCode()).as(fault).isEqualTo(503);
      assertThat(publication.headers().firstValue("Content-Type")).contains("application/problem+json");
      assertThat(publication.body()).contains("Service Unavailable").doesNotContain("Exception",key.toString());
      service.cleanup();
      var before=sendAs("GET","/assembled","",aliceAuth);
      assertThat(before.body()).isEqualTo("prior");
      assertThat(before.headers().firstValue("ETag")).isEqualTo(old.headers().firstValue("ETag"));
      assertThat(api("HEAD",session,"").headers().firstValue("Upload-Offset")).contains("6");
      assertThat(jdbc.queryForObject("SELECT used=5 AND reserved=15 FROM public.file_quota WHERE owner_id=?",
          Boolean.class,alice)).isTrue();
      assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_versions WHERE owner_id=?",Long.class,alice))
          .isOne();
    }
    storage.remove(key);
    storage.write(key,new java.io.ByteArrayInputStream("def".getBytes(StandardCharsets.US_ASCII)),3);
    assertThat(api("POST",session+"/publish","").statusCode()).isEqualTo(204);
    assertThat(sendAs("GET","/assembled","",aliceAuth).body()).isEqualTo("abcdef");
    assertThat(api("HEAD",untouched,"").headers().firstValue("Upload-Offset")).contains("0");
    assertThat(jdbc.queryForObject("SELECT used=11 AND reserved=9 FROM public.file_quota WHERE owner_id=?",
        Boolean.class,alice)).isTrue();
    assertThat(api("DELETE",untouched,"").statusCode()).isEqualTo(204);
    service.cleanup();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_objects WHERE owner_id=? AND state<>'PUBLISHED'",
        Long.class,alice)).isZero();
  }

  @Test
  void missingOrTruncatedContentCannotLookLikeASuccessfulDownload()throws Exception{
    var response=sendAs("PUT","/document","original",aliceAuth);
    assertThat(response.statusCode()).isEqualTo(201);
    UUID key=jdbc.queryForObject("SELECT object_id FROM public.file_versions WHERE owner_id=?",UUID.class,alice);
    for(String replacement:List.of("","cut")){
      storage.remove(key);
      if(!replacement.isEmpty())storage.write(key,new java.io.ByteArrayInputStream(
          replacement.getBytes(StandardCharsets.US_ASCII)),replacement.length());
      for(String range:List.of("","bytes=1-5")){
        var failed=range.isEmpty()?sendAs("GET","/document","",aliceAuth)
            :sendAs("GET","/document","",aliceAuth,"Range",range);
        assertThat(failed.statusCode()).as(replacement+range).isEqualTo(503);
        assertThat(failed.body()).isEmpty();
        for(String name:List.of("Content-Range","Content-Disposition","ETag","Last-Modified","Accept-Ranges"))
          assertThat(failed.headers().firstValue(name)).as(name).isEmpty();
        assertThat(failed.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(failed.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(failed.headers().firstValue("Content-Security-Policy")).isPresent();
      }
    }
    storage.remove(key);
    storage.write(key,new java.io.ByteArrayInputStream("original".getBytes(StandardCharsets.US_ASCII)),8);
    var restored=sendAs("GET","/document","",aliceAuth);
    assertThat(restored.body()).isEqualTo("original");
    assertThat(restored.headers().firstValue("ETag")).isEqualTo(response.headers().firstValue("ETag"));
  }

  @Test
  void interruptedPostgresCommitPreservesOldBytesHistoryAndIndependentReservations()throws Exception{
    var prior=sendAs("PUT","/committed","before",aliceAuth);
    String tag=prior.headers().firstValue("ETag").orElseThrow();
    var unrelated=upload("unrelated",129);
    var checkpoint=token(sendAs("REPORT","/",syncQuery("",false),aliceAuth).body());
    UUID parent=jdbc.queryForObject("SELECT id FROM public.file_nodes WHERE owner_id=? AND parent_id IS NULL",
        UUID.class,alice);
    // The test database is private. Kill only this test's own publication backend,
    // after immutable publication and all SQL effects, at the deferred-trigger boundary.
    jdbc.execute("""
        CREATE FUNCTION public.interrupted_version() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          PERFORM pg_terminate_backend(pg_backend_pid());
          RETURN NULL;
        END $$
        """);
    try{
      jdbc.execute("""
          CREATE CONSTRAINT TRIGGER stop_publication AFTER INSERT ON public.file_changes
          DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.parent_id='%s'::uuid)
          EXECUTE FUNCTION public.interrupted_version()
          """.formatted(parent));
      var stopped=sendAs("PUT","/committed","never visible",aliceAuth,"If-Match",tag);
      assertThat(stopped.statusCode()).isBetween(500,599);
      assertThat(stopped.body()).doesNotContain("PSQLException","file_changes","pg_terminate_backend");
    }finally{
      jdbc.execute("DROP FUNCTION public.interrupted_version() CASCADE");
    }
    var read=sendAs("GET","/committed","",aliceAuth);
    assertThat(read.body()).isEqualTo("before");
    assertThat(read.headers().firstValue("ETag")).contains(tag);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_versions WHERE owner_id=?",Integer.class,alice))
        .isOne();
    assertThat(token(sendAs("REPORT","/",syncQuery(checkpoint,false),aliceAuth).body())).isEqualTo(checkpoint);
    service.cleanup();
    assertThat(jdbc.queryForObject("SELECT used=6 AND reserved=129 FROM public.file_quota WHERE owner_id=?",
        Boolean.class,alice)).isTrue();
    assertThat(api("HEAD",unrelated,"").headers().firstValue("Upload-Offset")).contains("0");
    assertThat(sendAs("PUT","/committed","after",aliceAuth,"If-Match",tag).statusCode()).isEqualTo(204);
    assertThat(api("DELETE",unrelated,"").statusCode()).isEqualTo(204);
    assertThat(jdbc.queryForObject("SELECT used=11 AND reserved=0 FROM public.file_quota WHERE owner_id=?",
        Boolean.class,alice)).isTrue();
  }

  @Test
  void acknowledgedSegmentSurvivesLostCommitReplyAndRetry()throws Exception{
    String session=upload("joined",6);
    UUID id=UUID.fromString(session.substring(1));
    assertThat(api("PATCH",session,"abc","Upload-Offset","0").statusCode()).isEqualTo(204);
    UUID segment=jdbc.queryForObject("SELECT object_id FROM public.file_segments WHERE upload_id=?",
        UUID.class,id);
    // Replay exactly the compensation path following a lost COMMIT response.
    // The segment, not the caller's impression of success, determines the outcome.
    uploads.failed(id,segment,UUID.randomUUID());
    service.cleanup();
    assertThat(api("HEAD",session,"").headers().firstValue("Upload-Offset")).contains("3");
    assertThat(api("PATCH",session,"dup","Upload-Offset","0").statusCode()).isEqualTo(409);
    assertThat(api("PATCH",session,"def","Upload-Offset","3").statusCode()).isEqualTo(204);
    assertThat(api("POST",session+"/publish","").statusCode()).isEqualTo(201);
    assertThat(sendAs("GET","/joined","",aliceAuth).body()).isEqualTo("abcdef");
    service.cleanup();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_objects WHERE owner_id=? AND state<>'PUBLISHED'",
        Integer.class,alice)).isZero();
    assertThat(jdbc.queryForObject("SELECT used=6 AND reserved=0 FROM public.file_quota WHERE owner_id=?",
        Boolean.class,alice)).isTrue();
  }

  @Test
  void readLeaseProtectsPurgedContentAndCleanupReplaysAfterPhysicalRemoval()throws Exception{
    assertThat(sendAs("PUT","/retained","committed",aliceAuth).statusCode()).isEqualTo(201);
    UUID object=jdbc.queryForObject("SELECT id FROM public.file_objects WHERE owner_id=?",UUID.class,alice);
    UUID node=jdbc.queryForObject("SELECT node_id FROM public.file_versions WHERE owner_id=?",UUID.class,alice);
    UUID lease=jdbc.queryForObject("INSERT INTO public.file_downloads(object_id) VALUES (?) RETURNING id",
        UUID.class,object);
    assertThat(sendAs("DELETE","/retained","",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(retention("DELETE","/trash/"+node).statusCode()).isEqualTo(204);
    service.cleanup();
    try(var data=storage.open(object)){
      assertThat(data.readAllBytes()).isEqualTo("committed".getBytes(StandardCharsets.US_ASCII));
    }
    jdbc.update("UPDATE public.file_downloads SET expires_at=now()-interval '1 minute' WHERE id=?",lease);
    // A collector lost its storage response before deleting its database marker.
    storage.remove(object);
    service.cleanup();
    service.cleanup();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_objects WHERE owner_id=?",Integer.class,alice))
        .isZero();
    assertThat(jdbc.queryForObject("SELECT used=0 AND reserved=0 FROM public.file_quota WHERE owner_id=?",
        Boolean.class,alice)).isTrue();
    org.assertj.core.api.Assertions.assertThatThrownBy(()->storage.open(object).close())
        .isInstanceOfAny(java.io.IOException.class,software.amazon.awssdk.services.s3.model.NoSuchKeyException.class);
  }

  @Test
  void namespaceReplacementRefreshesDatesWithoutChangingStoredRevisionHistory()throws Exception{
    for(var folder:List.of("/from/","/to/")){
      assertThat(sendAs("MKCOL",folder,"",aliceAuth).statusCode()).isEqualTo(201);
      assertThat(sendAs("PUT",folder+"leaf",folder,aliceAuth).statusCode()).isEqualTo(201);
    }
    jdbc.update("""
        UPDATE public.file_versions v SET created_at=CASE n.name WHEN 'from' THEN timestamptz '2025-01-01'
          ELSE timestamptz '2025-01-02' END FROM public.file_nodes f JOIN public.file_nodes n ON n.id=f.parent_id
        WHERE v.node_id=f.id AND f.owner_id=?
        """,alice);
    String date=sendAs("HEAD","/to/leaf","",aliceAuth).headers().firstValue("Last-Modified").orElseThrow();
    var move=sendAs("MOVE","/from/","",aliceAuth,"Destination","/team/dav/to/");
    assertThat(move.statusCode()).isEqualTo(204);
    var read=sendAs("GET","/to/leaf","",aliceAuth,"If-Modified-Since",date);
    assertThat(read.statusCode()).isEqualTo(200);
    assertThat(read.body()).isEqualTo("/from/");
    var now=read.headers().firstValue("Last-Modified").orElseThrow();
    assertThat(now).isNotEqualTo(date);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_versions WHERE owner_id=? AND created_at<'2025-01-03'",
        Integer.class,alice)).isEqualTo(2);
    var report=syncQuery("",false).replace("<getetag/>","<getlastmodified/>");
    assertThat(sendAs("REPORT","/to/",report,aliceAuth).body()).contains(now);
    assertThat(sendAs("PROPFIND","/to/leaf","",aliceAuth,"Depth","0").body()).contains(now);
  }

  @Autowired BlobStore storage;

  @Test
  void cleanupCannotRetireAWriterWaitingForItsFirstFullBlock()throws Exception{
    for(boolean tus:List.of(false,true)){
      var session=tus?upload("late",5):"";
      // Flush exactly four bytes under a five-byte Content-Length. A fresh
      // HttpClient connection can buffer a publisher until the next chunk.
      UUID key;
      var tls=org.busystack.dav.testing.TestTls.instance().context();
      try(var socket=(javax.net.ssl.SSLSocket)tls.getSocketFactory().createSocket("127.0.0.1",port)){
        var parameters=socket.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(parameters);
        socket.setSoTimeout(30000);
        socket.startHandshake();
        var output=socket.getOutputStream();
        String start=tus?"PATCH /team/api/v1/uploads"+session:"PUT /team/dav/late";
        String type=tus?"application/offset+octet-stream":"application/octet-stream";
        String headers=start+" HTTP/1.1\r\nHost: 127.0.0.1:"+port+"\r\nAuthorization: "+aliceAuth
            +"\r\nContent-Length: 5\r\nContent-Type: "+type+"\r\nConnection: close\r\n"
            +(tus?"Tus-Resumable: 1.0.0\r\nUpload-Offset: 0\r\n":"")+"\r\n";
        output.write((headers+"part").getBytes(StandardCharsets.US_ASCII));
        output.flush();
        // The body remains shorter than a single S3 block. A committed write lease
        // precedes all storage effects, even if a different process runs cleanup.
        String active="""
            SELECT o.id FROM public.file_objects o JOIN public.file_downloads d ON d.object_id=o.id
            WHERE o.owner_id=? AND o.state='STAGING' AND o.bytes=?
            """;
        int bytes=tus?0:5;
        for(int i=0;i<300 &&
            jdbc.queryForList(active,UUID.class,alice,bytes).isEmpty();i++)Thread.sleep(50);
        key=jdbc.queryForObject(active,UUID.class,alice,bytes);
        assertThat(jdbc.update("""
            UPDATE public.file_objects SET deadline=clock_timestamp()-interval '1 second'
            WHERE owner_id=? AND state='STAGING'
            """,alice)).isEqualTo(tus?2:1);
        service.cleanup();
        assertThat(jdbc.queryForObject(active,UUID.class,alice,bytes)).isEqualTo(key);
        output.write(42);
        output.flush();
        var response=new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),
            StandardCharsets.ISO_8859_1));
        assertThat(response.readLine()).startsWith(tus?"HTTP/1.1 404 ":"HTTP/1.1 409 ");
      }
      if(tus)assertThat(api("HEAD",session,"").statusCode()).isEqualTo(404);
      assertThat(sendAs("GET","/late","",aliceAuth).statusCode()).isEqualTo(404);
      assertThat(jdbc.queryForObject("SELECT used=0 AND reserved=0 FROM public.file_quota WHERE owner_id=?",
          Boolean.class,alice)).isTrue();
      service.cleanup();
      assertThat(jdbc.queryForList("SELECT id FROM public.file_objects WHERE owner_id=?",UUID.class,alice)).isEmpty();
      assertThat(jdbc.queryForList("SELECT id FROM public.file_downloads WHERE object_id=?",UUID.class,key)).isEmpty();
      assertThatThrownBy(()->{try(var input=storage.open(key)){input.read();}}).isInstanceOfAny(
          java.nio.file.NoSuchFileException.class,software.amazon.awssdk.services.s3.model.NoSuchKeyException.class);
    }
  }

  @Test
  void delayedProviderWriteAfterSuccessfulDeleteGetsOneDurableRecheck()throws Exception{
    var key=UUID.randomUUID();
    jdbc.update("""
        INSERT INTO public.file_objects(id,owner_id,bytes,state,deadline)
        VALUES (?,?,0,'CLEANUP',now()-interval '1 minute')
        """,key,alice);
    service.cleanup();
    assertThat(jdbc.queryForObject("""
        SELECT recheck_at BETWEEN now()+interval '47 hours' AND now()+interval '48 hours'
        FROM public.file_retired_keys WHERE id=?
        """,Boolean.class,key)).isTrue();
    assertThatThrownBy(()->jdbc.update("""
        INSERT INTO public.file_objects(id,owner_id,bytes,state,deadline)
        VALUES (?,?,0,'STAGING',now()+interval '1 day')
        """,key,alice)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);

    // A provider accepts an earlier empty PUT after the writer is gone and
    // the first DELETE has already succeeded. No process remains to requeue it.
    storage.write(key,java.io.InputStream.nullInputStream(),0);
    service.cleanup();
    try(var bytes=storage.open(key)){assertThat(bytes.read()).isEqualTo(-1);}

    // After the second physical removal, roll back the database acknowledgement.
    // Only this disposable test key can trip the trigger.
    jdbc.execute("""
        CREATE FUNCTION public.fail_delete_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          -- Only a separately committed claim can exercise the retry check.
          -- A missing claim or a single transaction would wrongly remove
          -- the receipt, failing the assertion after cleanup.
          IF OLD.recheck_at>now() AND OLD.xmin<>pg_current_xact_id()::xid THEN
            RAISE EXCEPTION 'lost delete acknowledgement';
          END IF;
          RETURN OLD;
        END $$
        """);
    try{
      jdbc.execute("""
          CREATE TRIGGER fail_receipt BEFORE DELETE ON public.file_retired_keys
          FOR EACH ROW WHEN (OLD.id='%s'::uuid) EXECUTE FUNCTION public.fail_delete_receipt()
          """.formatted(key));
      assertThat(jdbc.update("UPDATE public.file_retired_keys SET recheck_at=now() WHERE id=?",key)).isOne();
      service.cleanup();
      assertThat(jdbc.queryForObject("""
          SELECT recheck_at BETWEEN now()+interval '14 minutes' AND now()+interval '15 minutes'
          FROM public.file_retired_keys WHERE id=?
          """,Boolean.class,key)).isTrue();
      assertThatThrownBy(()->{try(var input=storage.open(key)){input.read();}}).isInstanceOfAny(
          java.nio.file.NoSuchFileException.class,software.amazon.awssdk.services.s3.model.NoSuchKeyException.class);
    }finally{
      jdbc.execute("DROP FUNCTION public.fail_delete_receipt() CASCADE");
    }
    jdbc.update("UPDATE public.file_retired_keys SET recheck_at=now() WHERE id=?",key);
    service.cleanup();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_retired_keys WHERE id=?",
        Integer.class,key)).isZero();
  }

  @Test
  void staleRechecksCannotRemoveHistoryPublishedBytesOrInProgressSegments()throws Exception{
    assertThat(sendAs("PUT","/retained","old",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/retained","current",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(sendAs("PUT","/discard","trash",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("DELETE","/discard","",aliceAuth).statusCode()).isEqualTo(204);
    var id=upload("incoming",7);
    assertThat(api("PATCH",id,"segment","Upload-Offset","0").statusCode()).isEqualTo(204);
    var keys=jdbc.queryForList("""
        SELECT id FROM public.file_objects WHERE owner_id=? AND
          (state='PUBLISHED' OR id IN (SELECT object_id FROM public.file_segments))
        """,UUID.class,alice);
    assertThat(keys).hasSize(4);
    // Model a stale restore marker overlapping each registration, including
    // the upload's reservation and the separate segment object.
    assertThat(jdbc.update("""
        INSERT INTO public.file_retired_keys(id,recheck_at)
          SELECT id,now() FROM public.file_objects WHERE owner_id=?
        """,alice)).isEqualTo(5);
    service.cleanup();
    var observed=new ArrayList<String>();
    for(var key:keys){
      try(var input=storage.open(key)){observed.add(new String(input.readAllBytes(),StandardCharsets.UTF_8));}
    }
    assertThat(observed).containsExactlyInAnyOrder("old","current","trash","segment");
    assertThat(jdbc.queryForObject("""
        SELECT count(*) FROM public.file_retired_keys r JOIN public.file_objects b USING(id) WHERE b.owner_id=?
        """,Integer.class,alice)).isZero();
    assertThat(api("POST",id+"/publish","").statusCode()).isEqualTo(201);
    assertThat(sendAs("GET","/incoming","",aliceAuth).body()).isEqualTo("segment");
    assertThat(sendAs("GET","/retained","",aliceAuth).body()).isEqualTo("current");
  }

  @Test
  void lateCompletionAfterLossOfWriterLeaseRequeuesTheExactKey()throws Exception{
    // A worker suspended for more than a day resumes after a different worker
    // has expired its lease and swept the original staging record.
    var key=UUID.randomUUID();
    var bytes="late result".getBytes(StandardCharsets.UTF_8);
    new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status->{
      jdbc.update("""
          INSERT INTO public.file_objects(id,owner_id,bytes,state,deadline)
          VALUES (?,?,0,'STAGING',now()-interval '1 minute')
          """,key,alice);
      service.protectStage(key);
      jdbc.update("UPDATE public.file_downloads SET expires_at=now()-interval '1 minute' WHERE object_id=?",key);
    });
    service.cleanup();
    assertThat(jdbc.queryForList("SELECT id FROM public.file_objects WHERE id=?",UUID.class,key)).isEmpty();
    assertThatThrownBy(()->service.writeStage(alice,key,new java.io.ByteArrayInputStream(bytes),bytes.length))
        .isInstanceOfSatisfying(org.busystack.dav.protocol.DavException.class,ex->assertThat(ex.status()).isEqualTo(409));
    service.cleanup();
    assertThat(jdbc.queryForList("SELECT id FROM public.file_objects WHERE id=?",UUID.class,key)).isEmpty();
    assertThatThrownBy(()->{try(var input=storage.open(key)){input.read();}}).isInstanceOfAny(
        java.nio.file.NoSuchFileException.class,software.amazon.awssdk.services.s3.model.NoSuchKeyException.class);
  }

  @Test
  void sharedRefreshReturnsAllLocksAndOnlyExtendsTheRequestedOne()throws Exception{
    assertThat(sendAs("PUT","/leaf","data",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("DELETE","/leaf","",aliceAuth,"Depth","0").statusCode()).isEqualTo(204);
    assertThat(sendAs("PUT","/locked","data",aliceAuth).statusCode()).isEqualTo(201);
    var body=LOCK_INFO.replace("exclusive","shared");
    var first=sendAs("LOCK","/locked",body,aliceAuth).headers().firstValue("Lock-Token").orElseThrow();
    var second=sendAs("LOCK","/locked",body,aliceAuth).headers().firstValue("Lock-Token").orElseThrow();
    var other=UUID.fromString(second.substring("<urn:uuid:".length(),second.length()-1));
    String sql="SELECT expires_at FROM public.file_locks WHERE token=?";
    var before=jdbc.queryForObject(sql,java.sql.Timestamp.class,other);
    var refresh=sendAs("LOCK","/locked","",aliceAuth,"If","("+first+")","Timeout","Second-45");
    assertThat(refresh.statusCode()).isEqualTo(200);
    assertThat(refresh.headers().firstValue("Lock-Token")).isEmpty();
    assertThat(refresh.body()).contains("Second-45",first.substring(1,first.length()-1),other.toString());
    assertThat(jdbc.queryForObject(sql,java.sql.Timestamp.class,other)).isEqualTo(before);
    jdbc.update("UPDATE public.file_locks SET expires_at=clock_timestamp()-interval '1 second' WHERE token=?",other);
    assertThat(sendAs("LOCK","/locked","",aliceAuth,"If","("+second+")").statusCode()).isEqualTo(412);
  }

  @Test
  void durableOffsetsConcurrentPatchAndSeparateConditionalPublication()throws Exception{
    var options=api("OPTIONS","","");
    assertThat(options.statusCode()).isEqualTo(204);
    assertThat(options.headers().firstValue("Tus-Version")).hasValue("1.0.0");
    assertThat(options.headers().firstValue("Tus-Extension")).hasValue("creation,expiration,termination");
    var id=upload("joined",6);
    assertThat(api("PATCH",id,"abc","Upload-Offset","0").headers().firstValue("Upload-Offset")).hasValue("3");
    assertThat(api("PATCH",id,"dup","Upload-Offset","0").statusCode()).isEqualTo(409);
    assertThat(api("POST",id+"/publish","").statusCode()).isEqualTo(409);
    assertThat(api("HEAD",id,"").headers().firstValue("Upload-Offset")).hasValue("3");
    var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    try(executor){
      var one=executor.submit(()->api("PATCH",id,"def","Upload-Offset","3").statusCode());
      var two=executor.submit(()->api("PATCH",id,"def","Upload-Offset","3").statusCode());
      assertThat(List.of(one.get(),two.get())).containsExactlyInAnyOrder(204,409);
    }
    assertThat(sendAs("GET","/joined","",aliceAuth).statusCode()).isEqualTo(404);
    assertThat(api("POST",id+"/publish","").statusCode()).isEqualTo(201);
    assertThat(sendAs("GET","/joined","",aliceAuth).body()).isEqualTo("abcdef");
    assertThat(api("HEAD",id,"").statusCode()).isEqualTo(404);
    var changed=upload("joined",1);
    assertThat(api("PATCH",changed,"x","Upload-Offset","0").statusCode()).isEqualTo(204);
    assertThat(sendAs("PUT","/joined","new",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(api("POST",changed+"/publish","").statusCode()).isEqualTo(412);
    assertThat(api("HEAD",changed,"").headers().firstValue("Upload-Offset")).hasValue("1");
    assertThat(sendAs("GET","/joined","",aliceAuth).body()).isEqualTo("new");
    assertThat(api("DELETE",changed,"").statusCode()).isEqualTo(204);
    assertThat(jdbc.queryForObject("SELECT reserved FROM public.file_quota WHERE owner_id=?",Long.class,alice)).isZero();
  }
  private static String syncQuery(String cursor,boolean paged){
    return "<sync-collection xmlns='DAV:'><sync-token>"+cursor+"</sync-token><sync-level>1</sync-level>"
        +(paged?"<limit><nresults>1</nresults></limit>":"")
        +"<prop><getetag/><displayname/><lockdiscovery/></prop></sync-collection>";
  }

  @Test
  void syncChecksCurrentAuthorityEvenOnHistoricalPagesAndInvalidatesOldTokens()throws Exception{
    assertThat(sendAs("MKCOL","/visible/","",aliceAuth).statusCode()).isEqualTo(201);
    for(String item:List.of("a","b")){
      assertThat(sendAs("PUT","/visible/"+item,item,aliceAuth).statusCode()).isEqualTo(201);
    }
    var mount=grantFolder("visible",false);
    String cursor=token(shared("REPORT",mount,syncQuery("",true)).body());
    String checkpoint=token(shared("REPORT",mount,syncQuery("",false)).body());
    var move=sendAs("MOVE","/visible/b","",aliceAuth,"Destination","/team/dav/private");
    assertThat(move.statusCode()).isEqualTo(201);
    var hidden=sendAs("LOCK","/private",LOCK_INFO,aliceAuth);
    String lock=hidden.headers().firstValue("Lock-Token").orElseThrow();
    var retry=shared("REPORT",mount,syncQuery(cursor,false));
    assertThat(retry.statusCode()).isEqualTo(403);
    assertThat(retry.body()).contains("valid-sync-token").doesNotContain("private",lock.substring(1,lock.length()-1));
    var delta=shared("REPORT",mount,syncQuery(checkpoint,false));
    assertThat(delta.statusCode()).isEqualTo(207);
    assertThat(delta.body()).contains(mount+"b","404 Not Found").doesNotContain("private");
    checkpoint=token(delta.body());
    jdbc.update("UPDATE public.accounts SET enabled=false WHERE id=?",bob);
    assertThat(shared("REPORT",mount,syncQuery(checkpoint,false)).statusCode()).isIn(401,403);
    jdbc.update("UPDATE public.accounts SET enabled=true WHERE id=?",bob);
    assertThat(shared("REPORT",mount,syncQuery(checkpoint,false)).body()).contains("valid-sync-token");
    var next=token(shared("REPORT",mount,syncQuery("",false)).body());
    assertThat(next).isNotEqualTo(checkpoint);
    jdbc.update("UPDATE public.file_shared_tokens SET expires_at=now()-interval '1 minute' WHERE account_id=?",bob);
    var reissued=token(shared("REPORT",mount,syncQuery("",false)).body());
    assertThat(reissued).isNotEqualTo(next);
    assertThat(shared("REPORT",mount,syncQuery(next,false)).statusCode()).isEqualTo(403);
  }

  @Test
  void onlyIssuedCheckpointsWorkAndRecoveryRetiresEveryCursor()throws Exception{
    assertThat(sendAs("MKCOL","/sync/","",aliceAuth).statusCode()).isEqualTo(201);
    for(String file:List.of("a","b"))
      assertThat(sendAs("PUT","/sync/"+file,file,aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("MKCOL","/sync/c/","",aliceAuth).statusCode()).isEqualTo(201);
    var checkpoint=token(sendAs("REPORT","/sync/",syncQuery("",false),aliceAuth).body());
    String folderId=jdbc.queryForObject("SELECT id::text FROM public.file_nodes WHERE owner_id=? AND name='sync'",
        String.class,alice);
    String fabricated="urn:busystack:files:"+folderId+":1";
    assertThat(sendAs("REPORT","/sync/",syncQuery(fabricated,false),aliceAuth).body()).contains("valid-sync-token");
    var page=token(sendAs("REPORT","/sync/",syncQuery("",true),aliceAuth).body());
    var request="<propfind xmlns='DAV:'><prop><sync-token/></prop></propfind>";
    assertThat(sendAs("PROPFIND","/sync/",request,aliceAuth,"Depth","0").body()).contains(checkpoint);
    assertThat(sendAs("DELETE","/sync/c/","",aliceAuth,"If","</team/dav/sync/> (<"+checkpoint+">)")
        .statusCode()).isEqualTo(204);
    var deletion=sendAs("REPORT","/sync/",syncQuery(checkpoint,false),aliceAuth);
    assertThat(deletion.body()).contains("/sync/c/","404 Not Found");
    assertThat(sendAs("PUT","/sync/d","stale",aliceAuth,"If","</team/dav/sync/> (<"+checkpoint+">)")
        .statusCode()).isEqualTo(412);
    jdbc.update("UPDATE public.accounts SET enabled=false WHERE id=?",alice);
    jdbc.update("UPDATE public.accounts SET enabled=true WHERE id=?",alice);
    for(String old:List.of(checkpoint,page))
      assertThat(sendAs("REPORT","/sync/",syncQuery(old,false),aliceAuth).body()).contains("valid-sync-token");
    var current=token(sendAs("REPORT","/sync/",syncQuery("",false),aliceAuth).body());
    assertThat(current).isNotEqualTo(token(deletion.body()));
    var freshPage=token(sendAs("REPORT","/sync/",syncQuery("",true),aliceAuth).body());
    jdbc.update("UPDATE public.system_state SET recovery_epoch=gen_random_uuid()");
    for(String old:List.of(current,freshPage)){
      var rejected=sendAs("REPORT","/sync/",syncQuery(old,false),aliceAuth);
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(rejected.body()).contains("valid-sync-token");
    }
  }


  private String sync(String token)throws Exception{
    String request="<sync-collection xmlns='DAV:' xmlns:p='urn:test'><sync-token>"+token+"</sync-token>"
        +"<sync-level>1</sync-level><limit><nresults>1</nresults></limit>"
        +"<prop><getetag/><p:note/></prop></sync-collection>";
    var response=sendAs("REPORT","/changes/",request,aliceAuth,"Depth","0");
    assertThat(response.statusCode()).isEqualTo(207);
    return response.body();
  }

  private String token(String body) {
    var xml=org.busystack.dav.protocol.DavXml.parse(body.getBytes(StandardCharsets.UTF_8));
    return org.busystack.dav.protocol.DavXml.required(xml,"DAV:","sync-token").getTextContent();
  }

  @Test
  void deadPropertyAtomicityAndSyncRetryAfterMove()throws Exception{
    String folder="/changes/",file=folder+"b";
    assertThat(sendAs("MKCOL",folder,"",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT",folder+"a","one",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT",file,"two",aliceAuth).statusCode()).isEqualTo(201);
    String update="<propertyupdate xmlns='DAV:' xmlns:p='urn:test' xml:lang='es'>"
        +"<set><prop><p:note attr='test'>uno<p:child/>dos</p:note></prop></set></propertyupdate>";
    assertThat(sendAs("PROPPATCH",file,update,aliceAuth).body()).contains("200 OK");
    var invalid=sendAs("PROPPATCH",file,update.replace("uno","wrong").replace("</prop>","<getetag/></prop>"),aliceAuth);
    assertThat(invalid.statusCode()).isEqualTo(207);
    assertThat(invalid.body()).contains("403 Forbidden","424 Failed Dependency");
    var first=sync("");
    assertThat(first).contains("/changes/a","507 Insufficient Storage");
    assertThat(sendAs("MOVE",file,"",aliceAuth,"Destination","https://calendar.example/team/dav/changes/c")
        .statusCode()).isEqualTo(201);
    var second=sync(token(first));
    assertThat(second).contains("/changes/b","uno","dos","child","xml:lang").doesNotContain("wrong","/changes/c");
    assertThat(sync(token(first))).isEqualTo(second);
    var deleted=sync(token(second));
    assertThat(deleted).contains("404 Not Found","/changes/b");
    assertThat(sync(token(deleted))).contains("/changes/c","uno");
  }
  private HttpResponse<String> retention(String method,String path,String... headers)throws Exception{
    var builder=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team/api/v1"+path))
        .header("Authorization",aliceAuth).method(method,HttpRequest.BodyPublishers.noBody());
    if(headers.length>0)builder.headers(headers);
    return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void historyRestoreAndTrashPurgeKeepCopiesAlive()throws Exception{
    String href="?href=/team/dav/note";
    var one=sendAs("PUT","/note","old",aliceAuth);
    String id=one.headers().firstValue("ETag").orElseThrow().replace("\"","");
    var two=sendAs("PUT","/note","next",aliceAuth);
    String restore="/history/"+id+"/restore"+href;
    var history=retention("GET","/history"+href);
    assertThat(history.statusCode()).isEqualTo(200);
    assertThat(history.body()).contains(id,"checksum");
    assertThat(retention("POST",restore,"If-Match","\"stale\"").statusCode()).isEqualTo(412);
    var result=retention("POST",restore,"If-Match",two.headers().firstValue("ETag").orElseThrow());
    assertThat(result.statusCode()).isEqualTo(204);
    assertThat(result.headers().firstValue("ETag")).isNotEqualTo(one.headers().firstValue("ETag"));
    assertThat(sendAs("GET","/note","",aliceAuth).body()).isEqualTo("old");
    assertThat(sendAs("COPY","/note","",aliceAuth,"Destination","/team/dav/copy")
        .statusCode()).isEqualTo(201);
    assertThat(sendAs("DELETE","/note","",aliceAuth).statusCode()).isEqualTo(204);
    var trash=retention("GET","/trash");
    assertThat(trash.statusCode()).isEqualTo(200);
    var tree=tools.jackson.databind.json.JsonMapper.builder().build().readTree(trash.body());
    String item="/trash/"+tree.path("items").get(0).path("id").asString();
    assertThat(retention("POST",item+"/restore").statusCode()).isEqualTo(201);
    assertThat(sendAs("GET","/note","",aliceAuth).body()).isEqualTo("old");
    assertThat(sendAs("DELETE","/note","",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(retention("DELETE",item).statusCode()).isEqualTo(204);
    assertThat(retention("POST",item+"/restore").statusCode()).isEqualTo(404);
    assertThat(sendAs("GET","/copy","",aliceAuth).body()).isEqualTo("old");
    assertThat(jdbc.queryForObject("SELECT used FROM public.file_quota WHERE owner_id=?",Long.class,alice))
        .isEqualTo(3);
  }
  @Test
  void schemaScopedOrderingAndTruncationDoNotLeakOtherAccounts()throws Exception{
    var scope="<from><scope><href>/team/dav/</href><depth>infinity</depth></scope></from>";
    var schema="<query-schema-discovery xmlns='DAV:'><basicsearch>"+scope
        +"</basicsearch></query-schema-discovery>";
    assertThat(sendAs("SEARCH","/",schema,aliceAuth).body()).contains("basicsearchschema","searchable");
    assertThat(sendAs("MKCOL","/inside/","",aliceAuth).statusCode()).isEqualTo(201);
    for(var path:List.of("/small","/inside/large"))
      assertThat(sendAs("PUT",path,path,aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/hidden","private account content",bobAuth).statusCode()).isEqualTo(201);
    var search="<searchrequest xmlns='DAV:'><basicsearch><select><prop><displayname/>"
        +"<getcontentlength/></prop></select>"+scope+"<where><and><not><is-collection/></not>"
        +"<gt><prop><getcontentlength/></prop><literal>2</literal></gt></and></where>"
        +"<orderby><order><prop><getcontentlength/></prop><descending/></order></orderby>"
        +"<limit><nresults>1</nresults></limit></basicsearch></searchrequest>";
    var matches=sendAs("SEARCH","/",search,aliceAuth);
    assertThat(matches.statusCode()).isEqualTo(207);
    assertThat(matches.body()).contains("/inside/large","507 Insufficient Storage").doesNotContain("hidden","small");
    assertThat(sendAs("SEARCH","/",search.replace("infinity","1"),aliceAuth).body())
        .contains("/small").doesNotContain("/inside/large","hidden","507 Insufficient Storage");
    assertThat(sendAs("SEARCH","/",search.replace("is-collection","unknown"),aliceAuth)
        .statusCode()).isEqualTo(422);
  }

  @Test
  void aclReportsAndTransfersRespectVisibilityAndLockOwnership()throws Exception{
    assertThat(sendAs("MKCOL","/coll/","",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/coll/leaf","visible",aliceAuth).statusCode()).isEqualTo(201);
    String mount=grantFolder("coll",true);
    var query="<acl-principal-prop-set xmlns='DAV:'><prop><displayname/></prop></acl-principal-prop-set>";
    var view=shared("REPORT",mount+"leaf",query,"Depth","0");
    assertThat(view.statusCode()).isEqualTo(207);
    assertThat(view.body()).contains("Alice &amp; Calendar","Bob Tasks",alice.toString(),bob.toString());
    assertThat(shared("REPORT",mount,query,"Depth","1").statusCode()).isEqualTo(400);
    String schema="<principal-search-property-set xmlns='DAV:'/>";
    var properties=sendAs("REPORT","/coll/leaf",schema,aliceAuth,"Depth","0");
    assertThat(properties.statusCode()).isEqualTo(200);
    assertThat(properties.body()).contains("displayname","description","xml:lang");
    assertThat(sendAs("REPORT","/coll/",schema,aliceAuth,"Depth","1").statusCode()).isEqualTo(400);
    String held=shared("LOCK",mount,LOCK_INFO).headers().firstValue("Lock-Token").orElseThrow();
    String empty="<acl xmlns='DAV:'/>";
    assertThat(sendAs("ACL","/coll/",empty,aliceAuth,"If","("+held+")").statusCode()).isEqualTo(423);
    assertThat(shared("UNLOCK",mount,"","Lock-Token",held).statusCode()).isEqualTo(204);
    for(String method:List.of("COPY","MOVE")){
      String path="/"+method.toLowerCase(java.util.Locale.ROOT)+"/";
      var transfer=sendAs(method,"/coll/","",aliceAuth,"Destination","/team/dav"+path);
      assertThat(transfer.statusCode()).isEqualTo(201);
      var result=sendAs("REPORT",path,query,aliceAuth);
      assertThat(result.statusCode()).isEqualTo(207);
      assertThat(result.body()).contains("Alice &amp; Calendar");
      assertThat(result.body().contains("Bob Tasks")).isEqualTo(method.equals("MOVE"));
    }
    assertThat(shared("GET",mount+"leaf","").body()).isEqualTo("visible");
    assertThat(sendAs("ACL","/move/leaf",empty,aliceAuth).statusCode()).isEqualTo(405);
    jdbc.update("UPDATE public.accounts SET enabled=false WHERE id=?",bob);
    var disabled=sendAs("REPORT","/move/",query,aliceAuth);
    assertThat(disabled.statusCode()).isEqualTo(207);
    assertThat(disabled.body()).contains("404 Not Found",bob.toString(),"Alice &amp; Calendar")
        .doesNotContain("Bob Tasks");
    String unsupported=syncQuery("",false).replace(">1</sync-level>",">infinite</sync-level>");
    assertThat(sendAs("REPORT","/move/",unsupported,aliceAuth).body()).contains("sync-traversal-supported");
    assertThat(sendAs("REPORT","/move/",syncQuery("",false),aliceAuth,"Depth","1").statusCode())
        .isEqualTo(400);
  }

  @Test
  void expandsOnlyAuthorizedHrefsAndRestrictsPrincipalSearch() throws Exception {
    var expand="<expand-property xmlns='DAV:'><property name='current-user-principal'>"
        +"<property name='displayname'/><property name='principal-URL'><property name='resourcetype'/>"
        +"</property></property><property name='absent' namespace='urn:test'/></expand-property>";
    var result=sendAs("REPORT","/",expand,aliceAuth);
    assertThat(result.statusCode()).isEqualTo(207);
    assertThat(result.body()).contains("/team/api/v1/principals/"+alice+"/","Alice &amp; Calendar",
        "404 Not Found","principal-URL","resourcetype").doesNotContain("Bob Tasks",bob.toString());
    assertThat(sendAs("REPORT","/",expand.replace("displayname","bad:name"),aliceAuth)
        .statusCode()).isEqualTo(400);
    var find="<principal-property-search xmlns='DAV:'><property-search><prop><displayname/>"
        +"</prop><match>a</match></property-search><prop><displayname/></prop>"
        +"<apply-to-principal-collection-set/></principal-property-search>";
    var matches=sendAs("REPORT","/",find,aliceAuth,"Depth","0");
    assertThat(matches.statusCode()).isEqualTo(207);
    assertThat(matches.body()).contains("Alice &amp; Calendar").doesNotContain("Bob Tasks");
    assertThat(sendAs("REPORT","/",find,aliceAuth,"Depth","1").statusCode()).isEqualTo(400);
    var hidden=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team/api/v1/principals/"+bob+"/"))
        .header("Authorization",aliceAuth).header("Depth","0")
        .method("PROPFIND",HttpRequest.BodyPublishers.noBody()).build();
    assertThat(http.send(hidden,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
  }

  private HttpResponse<String> shared(String method,String path,String body,String... headers)throws Exception{
    var builder=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team/api/v1/shares"+path))
        .header("Authorization",bobAuth).method(method,HttpRequest.BodyPublishers.ofString(body));
    if(headers.length>0)builder.headers(headers);
    return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void sharedFolderBoundsSearchWritesLockOwnershipAndPagedTokens()throws Exception{
    assertThat(sendAs("MKCOL","/shared/","",aliceAuth).statusCode()).isEqualTo(201);
    for(String file:List.of("/shared/a","/shared/b","/private"))
      assertThat(sendAs("PUT",file,"original",aliceAuth).statusCode()).isEqualTo(201);
    UUID root=jdbc.queryForObject("SELECT id FROM public.file_nodes WHERE owner_id=? AND name='shared'",UUID.class,alice);
    String mount="/"+root+"/";
    String grant="<acl xmlns='DAV:'><ace><principal><href>/team/api/v1/principals/"+bob
        +"/</href></principal><grant><privilege><read/></privilege></grant></ace></acl>";
    assertThat(shared("GET",mount+"a","").statusCode()).isEqualTo(404);
    assertThat(sendAs("ACL","/shared/",grant,aliceAuth).statusCode()).isEqualTo(200);
    assertThat(shared("GET","","").body()).contains(root.toString()).doesNotContain("private");
    assertThat(shared("GET",mount+"a","").body()).isEqualTo("original");
    assertThat(shared("PUT",mount+"a","change").statusCode()).isEqualTo(403);
    var principalMatch="<principal-match xmlns='DAV:'><principal-property><owner/></principal-property>"
        +"<prop><displayname/><getetag/></prop></principal-match>";
    var byOwner=sendAs("REPORT","/shared/",principalMatch,aliceAuth,"Depth","0");
    assertThat(byOwner.statusCode()).isEqualTo(207);
    assertThat(byOwner.body()).contains("/shared/a","/shared/b","getetag").doesNotContain("private");
    var byReader=shared("REPORT",mount,principalMatch);
    assertThat(byReader.statusCode()).isEqualTo(207);
    assertThat(byReader.body()).doesNotContain("private",mount+"a",mount+"b");
    var byActor=principalMatch.replace("<owner/>","<current-user-principal/>");
    assertThat(shared("REPORT",mount,byActor).body()).contains(mount+"a",mount+"b").doesNotContain("private");
    assertThat(shared("REPORT",mount,byActor,"Depth","infinity").statusCode()).isEqualTo(400);
    assertThat(shared("REPORT",mount+"a",byActor).body()).contains("supported-report");
    String query="<searchrequest xmlns='DAV:'><basicsearch><select><prop><displayname/></prop></select>"
        +"<from><scope><href>/team/api/v1/shares"+mount+"</href><depth>1</depth></scope></from>"
        +"</basicsearch></searchrequest>";
    var matches=shared("SEARCH",mount,query);
    assertThat(matches.statusCode()).isEqualTo(207);
    assertThat(matches.body()).contains(mount+"a").doesNotContain("private");
    assertThat(shared("SEARCH",mount,query.replace("/team/api/v1/shares"+mount,"/team/dav/"))
        .statusCode()).isBetween(400,499);
    UUID group=UUID.randomUUID();
    jdbc.update("INSERT INTO public.sharing_groups(id,name,created_by) VALUES (?,?,?)",group,"Team-"+group,alice);
    jdbc.update("INSERT INTO public.sharing_group_members(group_id,account_id) VALUES (?,?)",group,bob);
    var write=grant.replace(bob.toString(),group.toString()).replace("</grant>","<privilege><write/></privilege></grant>");
    assertThat(sendAs("ACL","/shared/",write,aliceAuth).statusCode()).isEqualTo(200);
    assertThat(shared("MOVE",mount+"a","","Destination","/team/dav/b").statusCode()).isEqualTo(403);
    assertThat(shared("PUT",mount+"a","changed").statusCode()).isEqualTo(204);
    assertThat(sendAs("GET","/shared/a","",aliceAuth).body()).isEqualTo("changed");
    String lock="<lockinfo xmlns='DAV:'><lockscope><exclusive/></lockscope><locktype><write/></locktype></lockinfo>";
    var held=shared("LOCK",mount+"a",lock);
    assertThat(held.statusCode()).isEqualTo(200);
    String key=held.headers().firstValue("Lock-Token").orElseThrow();
    assertThat(sendAs("PUT","/shared/a","blocked",aliceAuth,"If","("+key+")").statusCode()).isEqualTo(423);
    assertThat(shared("UNLOCK",mount+"a","","Lock-Token",key).statusCode()).isEqualTo(204);
    var sync="<sync-collection xmlns='DAV:'><sync-token></sync-token><sync-level>1</sync-level>"
        +"<limit><nresults>1</nresults></limit><prop><getetag/></prop></sync-collection>";
    assertThat(shared("REPORT",mount,sync.replace("<prop><getetag/></prop>","")).statusCode()).isEqualTo(400);
    var first=shared("REPORT",mount,sync);
    assertThat(first.statusCode()).isEqualTo(207);
    String cursor=token(first.body());
    assertThat(cursor).startsWith("urn:busystack:shared-page:");
    var next=sync.replace("</sync-token>",cursor+"</sync-token>");
    assertThat(shared("REPORT",mount,next).statusCode()).isEqualTo(207);
    jdbc.update("DELETE FROM public.sharing_group_members WHERE group_id=?",group);
    assertThat(shared("REPORT",mount,next).statusCode()).isEqualTo(404);
    assertThat(shared("REPORT",mount,byActor).statusCode()).isEqualTo(404);
    jdbc.update("INSERT INTO public.sharing_group_members(group_id,account_id) VALUES (?,?)",group,bob);
    assertThat(shared("REPORT",mount,next).body()).contains("valid-sync-token");
    assertThat(sendAs("DELETE","/shared/","",aliceAuth).statusCode()).isEqualTo(204);
    assertThat(shared("GET",mount+"a","").statusCode()).isEqualTo(404);
  }

  @Test
  void extendedCollectionCreationCommitsAllPropertiesOrNone() throws Exception {
    String path="/ordered/";
    String create="<mkcol xmlns='DAV:' xmlns:p='urn:example'><set><prop><resourcetype><collection/>"
        +"</resourcetype>"
        +"<displayname>First</displayname></prop></set><set><prop><displayname>Second</displayname>"
        +"<p:note>Keep me</p:note></prop></set></mkcol>";
    var rejected=sendAs("MKCOL",path,create.replace("<p:note>","<getetag/><p:note>"),
        aliceAuth,"Content-Type","application/xml");
    assertThat(rejected.statusCode()).isEqualTo(403);
    assertThat(rejected.body()).contains("mkcol-response","424 Failed Dependency","cannot-modify-protected-property");
    assertThat(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0").statusCode()).isEqualTo(404);
    assertThat(sendAs("MKCOL",path,create,aliceAuth,"Content-Type","application/xml").statusCode()).isEqualTo(201);
    assertThat(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0").body())
        .contains("Second","Keep me").doesNotContain("First");
    assertThat(sendAs("OPTIONS",path,"",aliceAuth).headers().firstValue("DAV").orElseThrow())
        .contains("extended-mkcol");
  }

  @Test
  void searchAgreesWithPropfindOnDefinedPropertiesAndOrdersBoundComparisons() throws Exception {
    assertThat(sendAs("MKCOL","/set/","",aliceAuth).statusCode()).isEqualTo(201);
    for (String member : List.of("one", "two", "three"))
      assertThat(sendAs("PUT","/set/"+member,member,aliceAuth).statusCode()).isEqualTo(201);
    String patch="<propertyupdate xmlns='DAV:' xmlns:p='urn:text'><set><prop>"
        +"<p:empty/><displayname>Item_1</displayname></prop></set></propertyupdate>";
    assertThat(sendAs("PROPPATCH","/set/one",patch,aliceAuth).body()).contains("200 OK");
    assertThat(sendAs("PROPPATCH","/set/two",patch.replace("urn:text","urn:other")
        .replace("Item_1","ItemA1"),aliceAuth).body()).contains("200 OK");
    String scope="<scope><href>set/</href><depth>1</depth></scope>";
    String size="<prop><getcontentlength/></prop>";
    String title="<prop><displayname/></prop>";
    String query="<searchrequest xmlns='DAV:' xmlns:p='urn:text'><basicsearch><select><prop>"
        +"<displayname/><p:empty/></prop></select><from>"+scope+"</from><where><and>"
        +"<is-defined><prop><p:empty/></prop></is-defined>"
        +"<is-defined>"+size+"</is-defined><like>"+title+"<literal>Item\\_%</literal></like>"
        +"<or><eq>"+size+"<literal>3</literal></eq><lt>"+size+"<literal>1</literal></lt></or>"
        +"<gte>"+size+"<literal>3</literal></gte><lte>"+size+"<literal>3</literal></lte>"
        +"</and></where><orderby><order>"+size+"</order><order>"+title
        +"<descending/></order></orderby></basicsearch></searchrequest>";
    var result=sendAs("SEARCH","/",query,aliceAuth,"Content-Type","text/xml;charset=UTF-8");
    assertThat(result.statusCode()).isEqualTo(207);
    assertThat(result.body()).contains("/set/one","Item_1","urn:text").doesNotContain("/set/two","/set/three");
    String ordered=query.replaceFirst("<where>.*?</where>",
        "<where><is-defined><prop><resourcetype/></prop></is-defined></where>")
        .replace("<p:empty/>","<getcontentlength/>");
    var sorted=sendAs("SEARCH","/",ordered,aliceAuth).body();
    // C collation sorts underscore (U+005F) after A (U+0041). The secondary key is descending.
    assertThat(sorted).containsSubsequence("/set/</","/set/one","/set/two","/set/three");
    var ascending=sendAs("SEARCH","/",ordered.replace("<descending/>","<ascending/>"),aliceAuth);
    assertThat(ascending.body()).containsSubsequence("/set/</","/set/two","/set/one","/set/three");
    assertThat(sendAs("SEARCH","/",query.replace(scope,scope+scope),aliceAuth).body())
        .contains("search-multiple-scope-supported");
    assertThat(sendAs("SEARCH","/",query.replace("set/","missing/"),aliceAuth).body())
        .contains("search-scope-valid");
    assertThat(sendAs("SEARCH","/",query.replace("basicsearch","unsupported"),aliceAuth).body())
        .contains("search-grammar-supported");
    assertThat(sendAs("SEARCH","/",query.replace("<literal>3","<literal><invalid/>3"),aliceAuth)
        .statusCode()).isEqualTo(422);
    assertThat(sendAs("SEARCH","/",query,aliceAuth,"Content-Type","application/json")
        .statusCode()).isEqualTo(415);
  }

  @Test
  void indirectRefreshKeepsTheRootAndOverwriteCanReplaceACollection() throws Exception {
    String destination="https://calendar.example/team/dav/destination/";
    String info="<lockinfo xmlns='DAV:'><lockscope><exclusive/></lockscope>"
        +"<locktype><write/></locktype></lockinfo>";
    for(String operation:List.of("COPY","MOVE")) {
      assertThat(sendAs("MKCOL","/destination/","",aliceAuth).statusCode()).isEqualTo(201);
      assertThat(sendAs("PUT","/destination/child","abc",aliceAuth).statusCode()).isEqualTo(201);
      if ("COPY".equals(operation)) assertThat(sendAs("PUT","/file","replacement",aliceAuth).statusCode()).isEqualTo(201);
      var held=sendAs("LOCK","/destination/",info,aliceAuth,"Depth","infinity");
      var token=held.headers().firstValue("Lock-Token").orElseThrow();
      var refresh=sendAs("LOCK","/destination/child","",aliceAuth,"If","("+token+")");
      assertThat(refresh.statusCode()).isEqualTo(200);
      assertThat(refresh.body()).contains("lockroot",destination);
      assertThat(sendAs(operation,"/file","",aliceAuth,"Destination",destination).statusCode()).isEqualTo(423);
      assertThat(sendAs("UNLOCK","/destination/","",aliceAuth,"Lock-Token",token).statusCode()).isEqualTo(204);
      assertThat(sendAs(operation,"/file","",aliceAuth,"Destination",destination,"Overwrite","F")
          .statusCode()).isEqualTo(412);
      assertThat(sendAs(operation,"/file","",aliceAuth,"Destination",destination).statusCode()).isEqualTo(204);
      assertThat(sendAs("GET","/destination","",aliceAuth).body()).isEqualTo("replacement");
      assertThat(sendAs("DELETE","/destination","",aliceAuth).statusCode()).isEqualTo(204);
    }
  }

  @Test
  void purgeAndCleanupProtectAnOpenStreamThroughLeaseRenewal() throws Exception {
    var input = java.nio.file.Files.createTempFile(files,"response-",".bin");
    long length=32L*1024*1024;
    try (var file=new java.io.RandomAccessFile(input.toFile(),"rw")) {
      file.setLength(length);
      file.seek(length-1);
      file.write(71);
    }
    var put=http.send(request("/response",aliceAuth).PUT(HttpRequest.BodyPublishers.ofFile(input)).build(),
        HttpResponse.BodyHandlers.discarding());
    assertThat(put.statusCode()).isEqualTo(201);
    var object=jdbc.queryForObject("SELECT object_id FROM public.file_versions WHERE owner_id=?",UUID.class,alice);
    var response=http.send(request("/response",aliceAuth).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
    assertThat(response.statusCode()).isEqualTo(200);
    try (var body=response.body()) {
      // Pause consumption while another request purges the visible name and every revision.
      assertThat(jdbc.update("UPDATE public.file_downloads SET expires_at=now()+interval '2 minutes' WHERE object_id=?",
          object)).isOne();
      service.renewDownloads();
      assertThat(jdbc.queryForObject("SELECT expires_at>now()+interval '23 hours' FROM public.file_downloads WHERE object_id=?",
          Boolean.class,object)).isTrue();
      assertThat(sendAs("DELETE","/response","",aliceAuth).statusCode()).isEqualTo(204);
      var trash=retention("GET","/trash");
      var id=tools.jackson.databind.json.JsonMapper.builder().build().readTree(trash.body())
          .path("items").get(0).path("id").asString();
      assertThat(retention("DELETE","/trash/"+id).statusCode()).isEqualTo(204);
      service.cleanup();
      assertThat(jdbc.queryForObject("SELECT state FROM public.file_objects WHERE id=?",String.class,object))
          .isEqualTo("CLEANUP");
      var digest=java.security.MessageDigest.getInstance("SHA-256");
      try(var stream=new java.security.DigestInputStream(body,digest)){
        assertThat(stream.transferTo(java.io.OutputStream.nullOutputStream())).isEqualTo(length);
      }
      var expected=java.security.MessageDigest.getInstance("SHA-256");
      try(var stream=new java.security.DigestInputStream(java.nio.file.Files.newInputStream(input),expected)){
        stream.transferTo(java.io.OutputStream.nullOutputStream());
      }
      assertThat(digest.digest()).isEqualTo(expected.digest());
    } finally {
      java.nio.file.Files.delete(input);
    }
    for (int i=0;i<50 && jdbc.queryForObject("SELECT count(*) FROM public.file_downloads WHERE object_id=?",
        Integer.class,object)>0;i++) Thread.sleep(100);
    service.cleanup();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_objects WHERE id=?",Integer.class,object)).isZero();
  }

  @Test
  void recursiveLockFailureNamesTheBlockedMemberAndDoesNotLockSiblings() throws Exception {
    var info="<lockinfo xmlns='DAV:'><lockscope><exclusive/></lockscope>"
        +"<locktype><write/></locktype><owner>client</owner></lockinfo>";
    String folder="/locks/", child=folder+"child";
    assertThat(sendAs("MKCOL",folder,"",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT",child,"before",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("LOCK",child,info,aliceAuth,"Timeout","Second-4294967296").statusCode()).isEqualTo(400);
    var leaf=sendAs("LOCK",child,info,aliceAuth,"Timeout","Infinite, Second-120");
    assertThat(leaf.statusCode()).isEqualTo(200);
    String token=leaf.headers().firstValue("Lock-Token").orElseThrow();
    assertThat(leaf.headers().firstValue("Timeout")).contains("Second-120");
    assertThat(leaf.body()).contains("Second-120","client");
    var conflict=sendAs("LOCK",folder,info,aliceAuth);
    assertThat(conflict.statusCode()).isEqualTo(207);
    assertThat(conflict.headers().firstValue("Lock-Token")).isEmpty();
    assertThat(conflict.body()).contains("/locks/child","423 Locked","no-conflicting-lock","424 Failed Dependency");
    assertThat(sendAs("PUT",folder+"sibling","free",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT",child,"blocked",aliceAuth).statusCode()).isEqualTo(423);
    var refresh=sendAs("LOCK",child,"",aliceAuth,"If","("+token+")","Depth","1","Timeout","Second-420");
    assertThat(refresh.statusCode()).isEqualTo(200);
    assertThat(refresh.headers().firstValue("Lock-Token")).isEmpty();
    assertThat(refresh.headers().firstValue("Timeout")).contains("Second-420");
    assertThat(refresh.body()).contains("Second-420");
    assertThat(sendAs("UNLOCK",child,"",aliceAuth,"Lock-Token",token).statusCode()).isEqualTo(204);
    var full=sendAs("LOCK",folder,info,aliceAuth,"Timeout","Infinite");
    assertThat(full.statusCode()).isEqualTo(200);
    assertThat(full.headers().firstValue("Timeout")).contains("Second-600");
    assertThat(sendAs("PUT",folder+"sibling","blocked",aliceAuth).statusCode()).isEqualTo(423);
    assertThat(sendAs("UNLOCK",folder,"",aliceAuth,
        "Lock-Token",full.headers().firstValue("Lock-Token").orElseThrow()).statusCode()).isEqualTo(204);
  }

  @Test
  void searchArbitersDiscoverTheSameMethodsAndGrammarOverOptionsAndPropfind() throws Exception {
    assertThat(sendAs("MKCOL","/arbiters/","",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT","/arbiters/item","x",aliceAuth).statusCode()).isEqualTo(201);
    var propfind="<propfind xmlns='DAV:'><prop><supported-method-set/><supported-query-grammar-set/>"
        +"</prop></propfind>";
    for(String path:List.of("/","/arbiters/","/arbiters/item")){
      var options=sendAs("OPTIONS",path,"",aliceAuth);
      assertThat(options.statusCode()).isEqualTo(200);
      assertThat(options.headers().firstValue("DASL")).contains("<DAV:basicsearch>");
      var allowed=List.of(options.headers().firstValue("Allow").orElseThrow().split(", "));
      assertThat(allowed).contains("SEARCH","PROPFIND","OPTIONS","REPORT");
      if(path.endsWith("/"))assertThat(allowed).doesNotContain("GET","HEAD","PUT");
      else assertThat(allowed).contains("GET","HEAD","PUT").doesNotContain("ACL");
      var props=sendAs("PROPFIND",path,propfind,aliceAuth,"Depth","0");
      assertThat(props.statusCode()).isEqualTo(207);
      assertThat(props.body()).contains("basicsearch","supported-query-grammar").doesNotContain("404 Not Found");
      var document=org.busystack.dav.protocol.DavXml.parse(props.body().getBytes(StandardCharsets.UTF_8));
      var methods=document.getElementsByTagNameNS("DAV:","supported-method");
      var names=new java.util.ArrayList<String>();
      for (int i=0;i<methods.getLength();i++)
        names.add(((org.w3c.dom.Element)methods.item(i)).getAttribute("name"));
      assertThat(names).containsExactlyInAnyOrderElementsOf(allowed);
      assertThat(sendAs("PROPFIND",path,"",aliceAuth,"Depth","0").body())
          .doesNotContain("supported-query-grammar-set","supported-method-set");
      var edit="<propertyupdate xmlns='DAV:'><remove><prop><supported-method-set/>"
          +"<supported-query-grammar-set/></prop></remove></propertyupdate>";
      assertThat(sendAs("PROPPATCH",path,edit,aliceAuth).body()).contains("cannot-modify-protected-property");
    }
    var missing=sendAs("OPTIONS","/arbiters/unmapped","",aliceAuth);
    assertThat(missing.headers().firstValue("DASL")).isEmpty();
    assertThat(missing.headers().firstValue("Allow").orElseThrow()).contains("MKCOL","PUT","LOCK");
  }

  @Test
  void generatedSearchResultsAgreeWithIndependentNumericAndOrderingModel()throws Exception{
    String root="/model/";
    String absolute="https://calendar.example/team/dav/model/";
    assertThat(sendAs("MKCOL",root,"",aliceAuth).statusCode()).isEqualTo(201);
    record Fixture(String name,Integer bytes){}
    var fixtures=List.of(new Fixture("left",2),new Fixture("right",2),new Fixture("small",0),
        new Fixture("large",10),new Fixture("folder/",null));
    for(var f:fixtures){
      var created=f.bytes()==null?sendAs("MKCOL",root+f.name(),"",aliceAuth):
          sendAs("PUT",root+f.name(),"a".repeat(f.bytes()),aliceAuth);
      assertThat(created.statusCode()).isEqualTo(201);
    }
    var order=java.util.Comparator.comparing(Fixture::bytes,java.util.Comparator.nullsFirst(Integer::compare))
        .thenComparing(Fixture::name);
    String length="<prop><getcontentlength/></prop>";
    String query="<searchrequest xmlns='DAV:'><basicsearch><select><prop><displayname/></prop></select>"
        +"<from><scope><href>model/</href><depth>1</depth></scope></from><where>%s</where>"
        +"<orderby><order>"+length+"%s</order><order><prop><displayname/></prop>%s</order></orderby>"
        +"<limit><nresults>%d</nresults></limit></basicsearch></searchrequest>";
    // Each method has its own independently written expected predicate.
    for(String operator:List.of("eq","lt","lte","gt","gte")){
      for(boolean descending:List.of(false,true))for(int limit:List.of(1,10)){
        String expr="<"+operator+">"+length+"<literal>2</literal></"+operator+">";
        var expected=fixtures.stream().filter(f->f.bytes()!=null&&switch(operator){
          case "eq" -> f.bytes()==2;
          case "lt" -> f.bytes()<2;
          case "lte" -> f.bytes()<=2;
          case "gt" -> f.bytes()>2;
          case "gte" -> f.bytes()>=2;
          default -> throw new AssertionError(operator);
        }).sorted(descending?order.reversed():order).map(f->absolute+f.name()).toList();
        String dir=descending?"<descending/>":"<ascending/>";
        var result=responseXml(sendAs("SEARCH","/",query.formatted(expr,dir,dir,limit),aliceAuth),207);
        var rows=davChildren(result,"response");
        int count=Math.min(limit,expected.size());
        assertThat(rows).hasSize(count+(count<expected.size()?1:0));
        assertThat(rows.subList(0,count).stream().map(r->direct(r,"href").getTextContent()))
            .as("%s descending %s limit %d",operator,descending,limit)
            .containsExactlyElementsOf(expected.subList(0,count));
        if(count<expected.size()){
          assertThat(direct(rows.getLast(),"status").getTextContent()).contains("507");
          assertThat(direct(rows.getLast(),"href").getTextContent()).isEqualTo("https://calendar.example/team/dav/");
        }
      }
    }
    String defined="<is-defined>"+length+"</is-defined>";
    for(String broken:List.of(query.formatted(defined,"","",4).replace("<getcontentlength/>",
        "<getcontentlength>malformed</getcontentlength>"),
        query.formatted(defined,"","",4).replace("<displayname/>","<displayname><nested/></displayname>"),
        query.formatted(defined,"<ascending><bad/></ascending>","",4))){
      assertThat(sendAs("SEARCH","/",broken,aliceAuth).statusCode()).isEqualTo(422);
    }
  }

  @Test
  void searchUsesThreeValuedPredicatesAndPreservesLiteralWhitespace() throws Exception {
    String folder="/logic/";
    assertThat(sendAs("MKCOL",folder,"",aliceAuth).statusCode()).isEqualTo(201);
    assertThat(sendAs("PUT",folder+"one","1",aliceAuth).statusCode()).isEqualTo(201);
    String label="<propertyupdate xmlns='DAV:'><set><prop><displayname> A </displayname>"
        +"</prop></set></propertyupdate>";
    assertThat(sendAs("PROPPATCH",folder+"one",label,aliceAuth).body()).contains("200 OK");
    var template="<searchrequest xmlns='DAV:'><basicsearch><select><prop><displayname/><getetag/>"
        +"</prop></select><from><scope><href/><depth>1</depth></scope></from><where>%s</where>"
        +"</basicsearch></searchrequest>";
    var compare="<eq><prop><getcontentlength/></prop><literal>1</literal></eq>";
    var negated=sendAs("SEARCH",folder,template.formatted("<not>"+compare+"</not>"),aliceAuth);
    assertThat(negated.statusCode()).isEqualTo(207);
    assertThat(negated.body()).doesNotContain("/logic/");
    var inclusive=sendAs("SEARCH",folder,template.formatted("<or><is-collection/>"+compare+"</or>"),aliceAuth);
    assertThat(inclusive.body()).contains("/logic/</","/logic/one","404 Not Found");
    var literal="<eq><prop><displayname/></prop><literal> A </literal></eq>";
    assertThat(sendAs("SEARCH",folder,template.formatted(literal),aliceAuth).body()).contains("/logic/one");
    assertThat(sendAs("SEARCH",folder,template.formatted(literal.replace(" A ","A")),aliceAuth).body())
        .doesNotContain("/logic/one");
    for(String invalid:List.of("<is-collection>yes</is-collection>","text"+compare,
        compare.replace("<getcontentlength/>","<getcontentlength>1</getcontentlength>"),
        "<contains>abc</contains>",literal.replace("<eq>","<eq caseless='yes'>"),
        compare.replace("literal","typed-literal"),compare.replace(">1</literal>",">-1</literal>"))){
      assertThat(sendAs("SEARCH",folder,template.formatted(invalid),aliceAuth).statusCode()).isEqualTo(422);
    }
  }
}
