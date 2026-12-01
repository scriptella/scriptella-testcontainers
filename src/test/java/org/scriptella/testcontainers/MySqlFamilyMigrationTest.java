/*
 * Copyright 2026 The Scriptella Project Team.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.scriptella.testcontainers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "scriptella.migration.launcher", matches = ".+")
class MySqlFamilyMigrationTest {
    private static final String PASSWORD = "scriptella";
    private static final String STAMP = "2026-01-02 13:14:15.123456";

    @TempDir
    Path work;

    @Test
    void mysqlCopiesExplicitTimestampAndLeavesComputedColumnToTarget() throws Exception {
        migrate("mysql", "MYSQL", "mysql", "com.mysql.cj.jdbc.Driver",
                "?allowPublicKeyRetrieval=true&sslMode=DISABLED", true);
    }

    @Test
    void mariadbPreservesTemporalPrecisionInDdlAndRows() throws Exception {
        migrate("mariadb", "MARIADB", "mariadb", "org.mariadb.jdbc.Driver", "", false);
    }

    private void migrate(String engine, String envPrefix, String client, String driver, String urlOptions,
                         boolean computed) throws Exception {
        Properties images = new Properties();
        try (var input = getClass().getResourceAsStream("/database-images.properties")) {
            images.load(input);
        }
        try (var server = new GenericContainer<>(DockerImageName.parse(images.getProperty(engine + ".image")))
                .withEnv(envPrefix + "_ROOT_PASSWORD", PASSWORD)
                .withEnv(envPrefix + "_ROOT_HOST", "%")
                .withExposedPorts(3306)) {
            server.start();
            String jdbc = "jdbc:" + engine + "://" + server.getHost() + ":" + server.getMappedPort(3306) + "/";
            String source = jdbc + "migration_source" + urlOptions;
            String target = jdbc + "migration_target" + urlOptions;
            String computedColumn = computed ? ", calculated INT GENERATED ALWAYS AS (id + 1) STORED" : "";
            sql(server, client, """
                    CREATE DATABASE migration_source;
                    CREATE DATABASE migration_target;
                    CREATE TABLE migration_source.events (
                        id INT PRIMARY KEY,
                        stamp TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
                        wall DATETIME(6),
                        elapsed TIME(6),
                        label VARCHAR(30) DEFAULT 'it''s ready'%s
                    );
                    INSERT INTO migration_source.events (id, stamp, wall, elapsed)
                    VALUES (7, '%s', '%s', '13:14:15.987654');
                    """.formatted(computedColumn, STAMP, STAMP));

            Path ddl = work.resolve("schema.sql");
            cli("create-schema", "--source", source, "--source-user", "root",
                    "--source-password-env", "MIGRATION_PASSWORD", "--output", ddl.toString());
            String schema = Files.readString(ddl);
            for (String type : List.of("TIMESTAMP(6)", "DATETIME(6)", "TIME(6)")) {
                assertTrue(schema.contains(" " + type), schema);
            }
            assertTrue(schema.contains("DEFAULT 'it''s ready'"), schema);
            if (computed) {
                assertTrue(schema.contains("DEFAULT CURRENT_TIMESTAMP(6)"), schema);
                assertTrue(schema.contains("missing generation expression"), schema);
            }
            sql(server, client, "USE migration_target;\n" + schema);
            if (computed) {
                // The schema renderer leaves source generation expressions for operator review.
                sql(server, client, "ALTER TABLE migration_target.events DROP COLUMN calculated, ADD COLUMN calculated "
                        + "INT GENERATED ALWAYS AS (id + 1) STORED");
            }

            Path etl = work.resolve("migration.xml");
            cli("create-migration", "--source", source, "--source-user", "root",
                    "--source-password-env", "MIGRATION_PASSWORD", "--target", target, "--target-user", "root",
                    "--target-password-env", "MIGRATION_PASSWORD", "--output", etl.toString());
            String xml = Files.readString(etl);
            String insert = xml.lines().filter(line -> line.contains("INSERT INTO")).findFirst().orElseThrow();
            assertTrue(insert.contains("`stamp`"), insert);
            assertFalse(insert.contains("`calculated`"), insert);
            Files.writeString(work.resolve("connections.properties"),
                    properties("source", driver, source) + properties("target", driver, target));
            Files.writeString(etl, xml.replace("</description>",
                    "</description>\n<properties><include href=\"connections.properties\"/></properties>"));
            cli(etl.toString());

            assertEquals("7\t" + STAMP + "\t" + STAMP + "\t13:14:15.987654\tit's ready" + (computed ? "\t8" : ""),
                    sql(server, client, "SELECT id, stamp, wall, elapsed, label" + (computed ? ", calculated" : "")
                            + " FROM migration_target.events").strip());
        }
    }

    private static String properties(String prefix, String driver, String url) {
        return prefix + ".driver=" + driver + "\n" + prefix + ".url=" + url + "\n"
                + prefix + ".user=root\n" + prefix + ".password=" + PASSWORD + "\n";
    }

    private static String sql(GenericContainer<?> server, String client, String sql) throws Exception {
        var result = server.execInContainer(client, "-uroot", "-p" + PASSWORD, "-N", "-B", "-e", sql);
        assertEquals(0, result.getExitCode(), result.getStderr());
        return result.getStdout();
    }

    private void cli(String... args) throws Exception {
        var command = new ArrayList<>(List.of(System.getProperty("scriptella.migration.launcher")));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("MIGRATION_PASSWORD", PASSWORD);
        var process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }
}
