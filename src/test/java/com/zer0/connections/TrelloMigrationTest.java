package com.zer0.connections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/**
 * SMA-219: V19 on a database that already has a GitHub connection, in a scratch schema of the test database: the
 * GitHub row survives unchanged, a GitHub installation is still unique, and Trello rows need their secret.
 */
@SpringBootTest
@ActiveProfiles("test")
class TrelloMigrationTest {

    static final String SCHEMA = "v19_migration_check";

    @Autowired
    DataSource dataSource;

    @Autowired
    JdbcClient jdbc;

    Flyway flyway(String target) {
        return Flyway.configure().dataSource(dataSource).schemas(SCHEMA).defaultSchema(SCHEMA).createSchemas(true)
                .locations("classpath:db/migration").target(target).cleanDisabled(false).load();
    }

    @AfterEach
    void drop() {
        jdbc.sql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE").update();
    }

    @Test
    void githubRowsSurviveV19() {
        drop();
        flyway("18").migrate();
        String t = SCHEMA + ".tenant_connection";
        jdbc.sql("INSERT INTO " + t + " (tenant, provider, external_id, account_login) "
                + "VALUES ('smalltech', 'github', '4242', 'smallTechOrg')").update();

        flyway("19").migrate();

        assertThat(jdbc.sql("SELECT provider || ':' || external_id || '@' || account_login || ' ' "
                + "|| (secret_enc IS NULL) || (broken_reason IS NULL) FROM " + t).query(String.class).list())
                .containsExactly("github:4242@smallTechOrg truetrue");
        jdbc.sql("INSERT INTO " + SCHEMA + ".tenant (slug, name) VALUES ('acme', 'Acme')").update();
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO " + t + " (tenant, provider, external_id, account_login) "
                + "VALUES ('acme', 'github', '4242', 'smallTechOrg')").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO " + t + " (tenant, provider, external_id, account_login) "
                + "VALUES ('acme', 'trello', 'm1', 'bot')").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO " + t + " (tenant, provider, external_id, account_login) "
                + "VALUES ('acme', 'jira', 'j1', 'bot')").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.sql("INSERT INTO " + t + " (tenant, provider, external_id, account_login, secret_enc) "
                + "VALUES ('acme', 'trello', 'm1', 'bot', '\\x01'::bytea)").update();
        jdbc.sql("INSERT INTO " + t + " (tenant, provider, external_id, account_login, secret_enc) "
                + "VALUES ('smalltech', 'trello', 'm1', 'bot', '\\x01'::bytea)").update();
        assertThat(jdbc.sql("SELECT count(*) FROM " + t).query(Integer.class).single()).isEqualTo(3);
    }
}
