package org.busystack.webdav;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import javax.sql.DataSource;
import java.util.Set;
import org.busystack.dav.identity.IdentityConfiguration;
import org.busystack.dav.identity.IdentityMigrations;
import org.busystack.dav.security.DavProfile;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@org.springframework.scheduling.annotation.EnableScheduling
@SpringBootApplication
@Import({IdentityConfiguration.class, org.busystack.dav.management.AccountPageAdvice.class,
    org.busystack.dav.management.AccountHome.class})
public class BusyStackApplication {
  @Bean
  FlywayMigrationStrategy migrationOrder(DataSource database) {
    return domain -> IdentityMigrations.migrate(database, () -> {}, domain::migrate);
  }

  @Bean
  DavProfile profile() {
    return new DavProfile(Set.of("GET","HEAD","DELETE","POST","PUT","OPTIONS","PROPFIND","PROPPATCH",
        "MKCOL","COPY","MOVE","REPORT","ACL","LOCK","UNLOCK","SEARCH","PATCH"),
        Set.of(),Set.of("/api/v1"));
  }

  public static void main(String[] args) {
    var application = new SpringApplication(BusyStackApplication.class);
    application.addListeners(
        (org.springframework.context.ApplicationListener<
                org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent>)
            event -> {
              var environment = event.getEnvironment();
              long operations =
                  java.util.stream.Stream.of(
                          "busystack.bootstrap",
                          "busystack.issue-initialization-code",
                          "busystack.recover-account",
                          "busystack.recover-external-account")
                      .filter(name -> environment.getProperty(name, Boolean.class, false))
                      .count();
              if (operations > 1
                  || (operations == 1
                      && !"none"
                          .equalsIgnoreCase(
                              environment.getProperty("spring.main.web-application-type"))))
                throw new IllegalArgumentException(
                    "Choose one offline account operation and set spring.main.web-application-type=none");
            });
    var context = application.run(args);
    if ("none"
        .equalsIgnoreCase(context.getEnvironment().getProperty("spring.main.web-application-type")))
      context.close();
  }
}
