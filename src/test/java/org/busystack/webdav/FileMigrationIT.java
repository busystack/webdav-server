package org.busystack.webdav;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.busystack.dav.identity.IdentityMigrations;
import org.busystack.dav.testing.LoopbackContainers;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
class FileMigrationIT {
  @Container static final PostgreSQLContainer POSTGRES = LoopbackContainers.postgres();

  @Test
  void populatedV7UpgradeRollsBackOnIndexConflictAndRetriesWithoutRepair() {
    var database = new DriverManagerDataSource(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    var strategy = new BusyStackApplication().migrationOrder(database);
    var v7 = Flyway.configure().dataSource(database).schemas("webdav_migrations")
        .defaultSchema("webdav_migrations").locations("classpath:db/webdav")
        .target("7").cleanDisabled(true).baselineOnMigrate(false).load();
    strategy.migrate(v7);
    var sql = new JdbcTemplate(database);
    var account = UUID.randomUUID();
    var root = UUID.randomUUID();
    sql.update("INSERT INTO public.accounts(id,username,display_name) VALUES (?,'owner','Old owner')",account);
    sql.update("INSERT INTO public.file_nodes(id,owner_id,folder,name) VALUES (?,?,true,'')",root,account);
    String history = "SELECT version,checksum FROM webdav_migrations.flyway_schema_history "
        + "WHERE version IS NOT NULL AND version NOT IN ('8','9','10','11','12') ORDER BY installed_rank";
    var checksums = sql.queryForList(history);
    assertThat(checksums).hasSize(7);

    // Only the disposable fixture owns this competing index. The final V8 statement
    // must fail after adding the column, and PostgreSQL must roll back the whole unit.
    sql.execute("CREATE INDEX file_search_creation ON public.file_nodes(revision)");
    var latest = IdentityMigrations.stream(database, "webdav_migrations", "classpath:db/webdav");
    assertThatThrownBy(() -> strategy.migrate(latest)).isInstanceOf(FlywayException.class)
        .hasStackTraceContaining("file_search_creation");
    assertThat(sql.queryForObject("""
        SELECT count(*) FROM information_schema.columns
        WHERE table_schema='public' AND table_name='file_nodes' AND column_name='born_at'
        """,Integer.class)).isZero();
    assertThat(sql.queryForObject("""
        SELECT count(*) FROM webdav_migrations.flyway_schema_history WHERE version='8'
        """,Integer.class)).isZero();
    sql.execute("DROP INDEX public.file_search_creation");
    strategy.migrate(latest);
    assertThat(sql.queryForList(history)).isEqualTo(checksums);
    assertThat(sql.queryForObject("""
        SELECT count(*) FROM webdav_migrations.flyway_schema_history WHERE version='12' AND success
        """,Integer.class)).isEqualTo(1);
    assertThat(sql.queryForObject("SELECT count(*) FROM public.file_retired_keys",Integer.class)).isZero();
    assertThat(sql.queryForObject("""
        SELECT id FROM public.file_nodes WHERE owner_id=? AND born_at IS NULL
        """,UUID.class,account)).isEqualTo(root);
    var child = UUID.randomUUID();
    sql.update("INSERT INTO public.file_nodes(id,owner_id,parent_id,folder,name) VALUES (?,?,?,true,'new')",
        child,account,root);
    String read = "SELECT born_at FROM public.file_nodes WHERE id=?";
    Instant created = sql.queryForObject(read,java.sql.Timestamp.class,child).toInstant();
    strategy.migrate(latest);
    latest.validate();
    assertThat(sql.queryForObject(read,java.sql.Timestamp.class,child).toInstant()).isEqualTo(created);
    assertThat(sql.queryForObject("""
        SELECT count(*) FROM webdav_migrations.flyway_schema_history WHERE version IN ('8','9','10','11','12') AND success
        """,Integer.class)).isEqualTo(5);
  }
}
