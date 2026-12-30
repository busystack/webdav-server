package org.busystack.webdav;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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

    alice = accounts.provision("alice", "Alice & Calendar", "a secure Alice password", false);
    bob = accounts.provision("bob", "Bob Tasks", "a secure Bob password", false);
    aliceAuth =
        basic(
            "alice",
            accounts.issueDavCredential(alice, "client", Instant.now().plusSeconds(3600)).secret());
    bobAuth =
        basic(
            "bob",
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
    assertThat(jdbc.queryForObject("SELECT count(*) FROM public.file_versions",Integer.class)).isEqualTo(2);
  }
}
