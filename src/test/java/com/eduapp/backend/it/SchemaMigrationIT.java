package com.eduapp.backend.it;

import jakarta.persistence.Column;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.metamodel.EntityType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a brand-new server does: an EMPTY database, built by Flyway only, then checked by Hibernate.
 * The other integration tests let Hibernate create the schema, so only this test notices a missing migration.
 * Starting the context at all proves the migrations run and every entity column exists.
 */
@SpringBootTest
@ActiveProfiles("it")
@TestPropertySource(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"})
class SchemaMigrationIT {

    private static final String SERVER = "jdbc:postgresql://localhost:5432/";
    private static final String DB = "eduapp_migration_test";

    @DynamicPropertySource
    static void emptyDatabase(DynamicPropertyRegistry registry) throws SQLException {
        Map<String, String> dotEnv = AbstractIntegrationTest.readDotEnv();
        String user = AbstractIntegrationTest.creds("SPRING_DATASOURCE_USERNAME", dotEnv, "postgres");
        String password = AbstractIntegrationTest.creds("SPRING_DATASOURCE_PASSWORD", dotEnv, "postgres");
        try (Connection c = DriverManager.getConnection(SERVER + "postgres", user, password);
             Statement s = c.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + DB + " WITH (FORCE)");
            s.execute("CREATE DATABASE " + DB);
        }
        registry.add("spring.datasource.url", () -> SERVER + DB);
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManagerFactory emf;

    @Test
    void protectionsThatHibernateCannotCheckArePresent() {
        assertEquals(5, count("select count(*) from pg_policies where policyname = 'tenant_isolation'"));
        for (String index : List.of("uq_carts_user", "unique_attempt_question",
                "idx_uni_student_paper_std_attempt_in_progress", "idx_uni_student_paper_custom_attempt_in_progress",
                "paper_bundles_papers_pkey", "custom_bundle_papers_pkey")) {
            assertEquals(1, count("select count(*) from pg_indexes where indexname = '" + index + "'"), index);
        }
        assertEquals(1, count("select count(*) from system_config where config_key = 'custom_bundle_paper_price'"));
    }

    /** ddl-auto=validate ignores CHECK constraints, so a new enum value would only fail at insert time. */
    @Test
    void everyEnumValueIsAllowedByTheDatabase() {
        List<String> missing = new ArrayList<>();
        int checked = 0;
        for (EntityType<?> entity : emf.getMetamodel().getEntities()) {
            Class<?> type = entity.getJavaType();
            Table table = type.getAnnotation(Table.class);
            String tableName = table != null && !table.name().isEmpty() ? table.name() : snake(entity.getName());
            for (Field field : type.getDeclaredFields()) {
                Enumerated enumerated = field.getAnnotation(Enumerated.class);
                if (enumerated == null || enumerated.value() != EnumType.STRING || !field.getType().isEnum()) continue;
                Column column = field.getAnnotation(Column.class);
                String columnName = column != null && !column.name().isEmpty() ? column.name() : snake(field.getName());
                List<String> checks = jdbc.queryForList(
                        "select pg_get_constraintdef(c.oid) from pg_constraint c join pg_attribute a "
                                + "on a.attrelid = c.conrelid and a.attnum = any(c.conkey) "
                                + "where c.contype = 'c' and c.conrelid = ?::regclass and a.attname = ?",
                        String.class, tableName, columnName);
                for (String check : checks) {
                    checked++;
                    for (Object value : field.getType().getEnumConstants()) {
                        if (!check.contains("'" + value + "'")) missing.add(tableName + "." + columnName + "=" + value);
                    }
                }
            }
        }
        assertTrue(checked > 0, "found no enum constraints to check - is the lookup broken?");
        assertTrue(missing.isEmpty(), "add a migration that allows: " + missing);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private static String snake(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }
}
