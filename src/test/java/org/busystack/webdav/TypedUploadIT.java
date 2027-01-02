package org.busystack.webdav;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.testing.LoopbackContainers;
import org.busystack.dav.testing.TestTls;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Exercise the closed file-type policy on an isolated service, leaving the general DAV profile alone. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "busystack.public-base-url=https://calendar.example/team",
    "busystack.issuer=https://calendar.example/team",
    "busystack.upload.profile=utf8-text"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class TypedUploadIT {
  @TempDir static java.nio.file.Path files;
  @Container static final PostgreSQLContainer POSTGRES=LoopbackContainers.postgres();

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry){
    registry.add("busystack.files",()->files.toString());
    registry.add("spring.datasource.url",POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username",POSTGRES::getUsername);
    registry.add("spring.datasource.password",POSTGRES::getPassword);
    registry.add("server.ssl.enabled",()->true);
    registry.add("server.ssl.key-store",()->TestTls.instance().keyStore());
    registry.add("server.ssl.key-store-password",()->TestTls.instance().password());
  }

  @LocalServerPort int port;
  @Autowired AccountService accounts;
  @Autowired JdbcTemplate db;
  private UUID owner;
  private String credential;
  private final HttpClient client=HttpClient.newBuilder().sslContext(TestTls.instance().context()).build();

  @BeforeEach
  void prepare(){
    String user="type"+UUID.randomUUID().toString().substring(0,8);
    owner=accounts.provision(user,"Reviewer","typed service test account",false);
    var secret=accounts.issueDavCredential(owner,"client",Instant.now().plusSeconds(3600)).secret();
    credential="Basic "+Base64.getEncoder().encodeToString((user+":"+secret).getBytes(StandardCharsets.US_ASCII));
  }

  private HttpResponse<String> expect(int status,String method,String path,byte[] body,String... headers)throws Exception{
    var request=HttpRequest.newBuilder(URI.create("https://127.0.0.1:"+port+"/team"+path))
        .header("Authorization",credential).method(method,HttpRequest.BodyPublishers.ofByteArray(body));
    if(headers.length>0)request.headers(headers);
    if(path.startsWith("/api/v1/uploads"))request.header("Tus-Resumable","1.0.0");
    if(method.equals("PATCH"))request.header("Content-Type","application/offset+octet-stream");
    var response=client.send(request.build(),HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    assertThat(response.statusCode()).as("%s %s",method,path).isEqualTo(status);
    return response;
  }

  private static final byte[] EMPTY=new byte[0];
  private static final byte[] TEXT="Résumé\n漢字\t☃".getBytes(StandardCharsets.UTF_8);
  private static final String UPLOADS="/api/v1/uploads";

  @Test
  void onlyVerifiedTextCanBePublishedRenamedCopiedOrRestored()throws Exception{
    expect(201,"MKCOL","/dav/review/",EMPTY);
    String source="/dav/review/one.txt";
    var first=expect(201,"PUT",source,TEXT,"Content-Type","text/plain; charset=\"UTF-8\"");
    String original=first.headers().firstValue("ETag").orElseThrow();
    for(String invalid:List.of("/dav/one","/dav/one.txt.exe","/dav/.txt"))
      expect(403,"PUT",invalid,TEXT);
    expect(415,"PUT",source,TEXT,"Content-Type","image/png");
    expect(415,"PUT",source,TEXT,"Content-Type","text/plain;charset=ISO-8859-1");
    for(byte[] invalid:List.of(new byte[]{0,1,2},new byte[]{(byte)0xc3},new byte[]{(byte)0xff,(byte)0xfe},
        new byte[]{(byte)0xc0,(byte)0xaf},"a\u0085".getBytes(StandardCharsets.UTF_8))){
      expect(415,"PUT",source,invalid);
      assertThat(expect(200,"HEAD",source,EMPTY).headers().firstValue("ETag")).contains(original);
    }
    var download=expect(200,"GET",source,EMPTY);
    assertThat(download.body()).isEqualTo(new String(TEXT,StandardCharsets.UTF_8));
    assertThat(download.headers().firstValue("Content-Type")).contains("text/plain;charset=UTF-8");
    assertThat(download.headers().firstValue("Content-Disposition")).contains("attachment; filename=\"download.txt\"");
    expect(204,"PUT",source,"new".getBytes(StandardCharsets.UTF_8));
    String version=original.replace("\"","");
    String restore="/api/v1/history/"+version+"/restore?href=/team"+source;
    expect(204,"POST",restore,EMPTY);
    assertThat(expect(200,"GET",source,EMPTY).body()).isEqualTo(download.body());
    for(String method:List.of("COPY","MOVE"))
      expect(403,method,source,EMPTY,"Destination","/team/dav/invalid.svg");
    expect(201,"COPY",source,EMPTY,"Destination","/team/dav/valid.TXT");
    expect(201,"MOVE","/dav/valid.TXT",EMPTY,"Destination","/team/dav/moved.txt");
    assertThat(expect(200,"GET","/dav/moved.txt",EMPTY).body()).isEqualTo(download.body());
    var folder=db.queryForObject("SELECT id FROM public.file_nodes WHERE owner_id=? AND name='review'",UUID.class,owner);
    String recover="/api/v1/trash/"+folder+"/restore";
    expect(204,"DELETE","/dav/review/",EMPTY);
    expect(201,"POST",recover,EMPTY);
    // Simulate a retained object predating the policy. A .txt label and
    // plausible MIME value alone cannot authorize any release of its bytes.
    db.update("UPDATE public.file_objects SET verified_text=false WHERE owner_id=?",owner);
    expect(403,"GET",source,EMPTY);
    expect(403,"POST",restore,EMPTY);
    for(String method:List.of("COPY","MOVE")){
      var refused=expect(207,method,"/dav/review/",EMPTY,"Destination","/team/dav/new/");
      assertThat(refused.body()).contains("/team/dav/new/one.txt","403 Forbidden");
      expect(404,"PROPFIND","/dav/new/",EMPTY,"Depth","0");
    }
    expect(204,"DELETE","/dav/review/",EMPTY);
    expect(403,"POST",recover,EMPTY);
    expect(404,"PROPFIND","/dav/review/",EMPTY,"Depth","0");
    assertThat(db.queryForObject("SELECT reserved FROM public.file_quota WHERE owner_id=?",Long.class,owner)).isZero();
  }

  private String create(String target,int size)throws Exception{
    var admitted=expect(201,"POST",UPLOADS,EMPTY,"Upload-Length",Integer.toString(size),
        "Destination","/team/dav/"+target);
    String location=admitted.headers().firstValue("Location").orElseThrow();
    return location.substring(location.indexOf(UPLOADS));
  }

  @Test
  void segmentBoundariesDoNotAuthorizeIncompleteOrMislabelledContent()throws Exception{
    expect(403,"POST",UPLOADS,EMPTY,"Upload-Length","0","Destination","/team/dav/code.html");
    expect(413,"POST",UPLOADS,EMPTY,"Upload-Length","26214401","Destination","/team/dav/huge.txt");
    String valid=create("split.txt",3);
    expect(204,"PATCH",valid,new byte[]{(byte)0xe2},"Upload-Offset","0");
    expect(204,"PATCH",valid,new byte[]{(byte)0x82,(byte)0xac},"Upload-Offset","1");
    expect(201,"POST",valid+"/publish",EMPTY);
    assertThat(expect(200,"GET","/dav/split.txt",EMPTY).body()).isEqualTo("€");
    String bad=create("split.txt",2);
    expect(204,"PATCH",bad,new byte[]{(byte)0xe2,0},"Upload-Offset","0");
    expect(415,"POST",bad+"/publish",EMPTY);
    assertThat(expect(200,"GET","/dav/split.txt",EMPTY).body()).isEqualTo("€");
    assertThat(expect(200,"HEAD",bad,EMPTY).headers().firstValue("Upload-Offset")).contains("2");
    expect(204,"DELETE",bad,EMPTY);
    assertThat(db.queryForObject("SELECT used=3 AND reserved=0 FROM public.file_quota WHERE owner_id=?",
        Boolean.class,owner)).isTrue();
    String lock="<lockinfo xmlns='DAV:'><locktype><write/></locktype><lockscope><exclusive/></lockscope></lockinfo>";
    expect(403,"LOCK","/dav/empty.exe",lock.getBytes(StandardCharsets.UTF_8),"Content-Type","application/xml");
    expect(201,"LOCK","/dav/empty.txt",lock.getBytes(StandardCharsets.UTF_8),"Content-Type","application/xml");
    assertThat(expect(200,"GET","/dav/empty.txt",EMPTY).body()).isEmpty();
  }
}
