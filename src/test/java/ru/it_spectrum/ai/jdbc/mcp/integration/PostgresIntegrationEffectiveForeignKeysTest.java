package ru.it_spectrum.ai.jdbc.mcp.integration;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import ru.it_spectrum.ai.jdbc.mcp.config.DataSourceConfig;
import ru.it_spectrum.ai.jdbc.mcp.config.DatabaseKind;
import ru.it_spectrum.ai.jdbc.mcp.config.JdbcProperties;
import ru.it_spectrum.ai.jdbc.mcp.config.JsonConfig;
import ru.it_spectrum.ai.jdbc.mcp.dialect.PostgresDialect;
import ru.it_spectrum.ai.jdbc.mcp.metadata.MetadataService;
import ru.it_spectrum.ai.jdbc.mcp.metadata.PassThroughStructureSnapshotStore;
import ru.it_spectrum.ai.jdbc.mcp.metadata.SchemaContextService;
import ru.it_spectrum.ai.jdbc.mcp.metadata.SqliteStructureSnapshotStore;
import ru.it_spectrum.ai.jdbc.mcp.metadata.StatsService;
import ru.it_spectrum.ai.jdbc.mcp.metadata.StructureSnapshotStore;
import ru.it_spectrum.ai.jdbc.mcp.model.Opaque;
import ru.it_spectrum.ai.jdbc.mcp.model.metadata.ForeignKey;
import ru.it_spectrum.ai.jdbc.mcp.model.metadata.IncomingForeignKey;
import ru.it_spectrum.ai.jdbc.mcp.model.metadata.TableDescription;
import ru.it_spectrum.ai.jdbc.mcp.sql.QueryAnalysisService;
import ru.it_spectrum.ai.jdbc.mcp.sql.QueryLintService;
import ru.it_spectrum.ai.jdbc.mcp.sql.ReadOnlyGuard;
import ru.it_spectrum.ai.jdbc.mcp.sql.SqlExecutor;
import ru.it_spectrum.ai.jdbc.mcp.usage.CatalogTestSupport;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** Dedicated fixture: PostgreSQL creates both target-side clones and source-side inherited FKs. */
@Tag("integration")
class PostgresIntegrationEffectiveForeignKeysTest {
    private static final String SCHEMA = "effective_fk";
    private static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("effective_fk").withUsername("admin").withPassword("admin");
    private static final List<String> TABLES = List.of(
            "target", "target_low", "target_low_a", "target_low_b", "target_high",
            "root_source", "direct_source", "source", "source_low", "source_low_a", "source_low_b", "source_high",
            "plain_target", "plain_source", "plain_source_low", "plain_source_high");
    private static HikariDataSource pool;
    private static JdbcProperties properties;
    private static final PostgresDialect DIALECT = new PostgresDialect();
    private static SqlExecutor executor;
    private static StatsService stats;

    @BeforeAll
    static void start() throws Exception {
        PG.start();
        admin(
                "CREATE SCHEMA " + SCHEMA,
                "SET search_path TO " + SCHEMA,
                "CREATE TABLE target (tenant INT, id INT, PRIMARY KEY (tenant,id)) PARTITION BY RANGE (tenant)",
                "CREATE TABLE target_low PARTITION OF target FOR VALUES FROM (0) TO (100) PARTITION BY RANGE (id)",
                "CREATE TABLE target_low_a PARTITION OF target_low FOR VALUES FROM (0) TO (100)",
                "CREATE TABLE target_low_b PARTITION OF target_low FOR VALUES FROM (100) TO (200)",
                "CREATE TABLE target_high PARTITION OF target FOR VALUES FROM (100) TO (200)",
                // Intentionally reverse the declared column order relative to physical table order.
                "CREATE TABLE root_source (tenant_ref INT, id_ref INT, "
                        + "CONSTRAINT root_fk FOREIGN KEY (id_ref,tenant_ref) REFERENCES target(id,tenant), "
                        + "CONSTRAINT independent_fk FOREIGN KEY (id_ref,tenant_ref) REFERENCES target(id,tenant) ON DELETE CASCADE DEFERRABLE)",
                "CREATE INDEX reversed_fk_index ON root_source(tenant_ref,id_ref)",
                "CREATE TABLE direct_source (tenant_ref INT, id_ref INT, "
                        + "CONSTRAINT direct_fk FOREIGN KEY (id_ref,tenant_ref) REFERENCES target_low_a(id,tenant))",
                "CREATE INDEX direct_fk_index ON direct_source(id_ref,tenant_ref)",
                "CREATE TABLE source (bucket INT, tenant_ref INT, id_ref INT, "
                        + "CONSTRAINT source_fk FOREIGN KEY (id_ref,tenant_ref) REFERENCES target(id,tenant)) PARTITION BY RANGE(bucket)",
                "CREATE TABLE source_low PARTITION OF source FOR VALUES FROM (0) TO (100) PARTITION BY RANGE(id_ref)",
                "CREATE TABLE source_low_a PARTITION OF source_low FOR VALUES FROM (0) TO (100)",
                "CREATE TABLE source_low_b PARTITION OF source_low FOR VALUES FROM (100) TO (200)",
                "CREATE TABLE source_high PARTITION OF source FOR VALUES FROM (100) TO (200)",
                "CREATE TABLE plain_target (id INT PRIMARY KEY)",
                "CREATE TABLE plain_source (bucket INT, target_id INT, "
                        + "CONSTRAINT plain_fk FOREIGN KEY(target_id) REFERENCES plain_target(id)) PARTITION BY RANGE(bucket)",
                "CREATE TABLE plain_source_low PARTITION OF plain_source FOR VALUES FROM (0) TO (100)",
                "CREATE TABLE plain_source_high PARTITION OF plain_source FOR VALUES FROM (100) TO (200)",
                "CREATE USER fk_reader WITH PASSWORD 'reader'",
                "GRANT USAGE ON SCHEMA " + SCHEMA + " TO fk_reader",
                "GRANT SELECT ON ALL TABLES IN SCHEMA " + SCHEMA + " TO fk_reader");
        properties = new JdbcProperties(PG.getJdbcUrl(), "fk_reader", "reader", SCHEMA,
                10, 1000, 100, "strict", 2, 0, 10_000, 5_000, 60_000);
        pool = DataSourceConfig.createDataSource(properties, DatabaseKind.POSTGRESQL, "effective-fk-test");
        executor = new SqlExecutor(pool, DIALECT, properties, new ReadOnlyGuard(properties));
        stats = new StatsService(executor, DIALECT, properties);
    }

    @AfterAll
    static void stop() {
        if (pool != null) pool.close();
        PG.stop();
    }

    @Test
    void catalogReallyContainsTargetClonesAndSourceInheritance() throws Exception {
        assertThat(catalogCount("c.conrelid = 'effective_fk.root_source'::regclass AND c.contype='f'"))
                .isGreaterThan(2);
        assertThat(catalogCount("c.contype='f' AND p.oid=c.conparentid AND p.conrelid=c.conrelid"))
                .isGreaterThan(0);
        assertThat(catalogCount("c.contype='f' AND p.oid=c.conparentid AND p.conrelid<>c.conrelid"))
                .isGreaterThanOrEqualTo(4);
        assertThat(executor.query("SELECT current_setting('transaction_read_only')", List.of(), 1, 10).rows().getFirst().values())
                .contains("on");
    }

    @Test
    void tableAndSchemaSqlKeepOnlyEffectiveForeignKeysAndPreserveKeyOrder() throws Exception {
        var schemaRows = executor.queryInternal(DIALECT.schemaConstraintsQuery(), List.of(SCHEMA), 1000).rows();
        List<Map<String, Object>> schemaFks = schemaRows.stream()
                .filter(row -> "FOREIGN_KEY".equals(row.get("type"))).toList();
        assertThat(schemaFks).hasSize(11);
        for (String table : TABLES) {
            var tableRows = executor.queryInternal(DIALECT.tableConstraintsQuery(), List.of(SCHEMA, table), 1000).rows();
            var expected = schemaRows.stream().filter(row -> table.equals(row.get("table_name"))).toList();
            assertThat(tableRows).as("single-table versus schema SQL: %s", table)
                    .containsExactlyElementsOf(expected);
        }
        assertThat(schemaFks.stream().filter(row -> "root_source".equals(row.get("table_name"))).toList())
                .extracting(row -> row.get("name"), row -> row.get("columns"),
                        row -> row.get("referenced_table"), row -> row.get("referenced_columns"))
                .containsExactly(tuple("independent_fk", "id_ref,tenant_ref", "target", "id,tenant"),
                        tuple("root_fk", "id_ref,tenant_ref", "target", "id,tenant"));
        assertThat(schemaFks.stream().filter(row -> "direct_source".equals(row.get("table_name"))).toList())
                .singleElement().satisfies(row -> assertThat(row.get("referenced_table")).isEqualTo("target_low_a"));
        for (String source : List.of("source", "source_low", "source_low_a", "source_low_b", "source_high")) {
            assertThat(schemaFks.stream().filter(row -> source.equals(row.get("table_name"))).toList())
                    .singleElement().satisfies(row -> assertThat(row.get("referenced_table")).isEqualTo("target"));
        }
        for (String source : List.of("plain_source", "plain_source_low", "plain_source_high")) {
            assertThat(schemaFks.stream().filter(row -> source.equals(row.get("table_name"))).toList())
                    .singleElement().satisfies(row -> assertThat(row.get("referenced_table")).isEqualTo("plain_target"));
        }
    }

    @Test
    void metadataBatchAndIncomingReferencesDoNotInventReferencesToTargetPartitions() throws Exception {
        MetadataService service = metadata(new PassThroughStructureSnapshotStore());
        Map<String, TableDescription> batch = service.describeTables(SCHEMA, TABLES);
        for (String table : TABLES) {
            TableDescription single = service.describeTable(SCHEMA, table);
            TableDescription bulk = batch.get(SCHEMA + "." + table);
            assertThat(bulk.foreignKeys()).as(table).isEqualTo(single.foreignKeys());
            assertThat(bulk.referencedBy()).as(table).containsExactlyInAnyOrderElementsOf(single.referencedBy());
        }
        assertThat(batch.get(SCHEMA + ".root_source").foreignKeys()).extracting(ForeignKey::name)
                .containsExactlyInAnyOrder("root_fk", "independent_fk");
        assertThat(incoming(batch.get(SCHEMA + ".target"))).extracting(IncomingForeignKey::fromTable)
                .containsExactlyInAnyOrder("root_source", "root_source", "source", "source_low", "source_low_a", "source_low_b", "source_high");
        assertThat(incoming(batch.get(SCHEMA + ".target_low"))).isEmpty();
        assertThat(incoming(batch.get(SCHEMA + ".target_low_b"))).isEmpty();
        assertThat(incoming(batch.get(SCHEMA + ".target_high"))).isEmpty();
        assertThat(incoming(batch.get(SCHEMA + ".target_low_a"))).extracting(IncomingForeignKey::fromTable)
                .containsExactly("direct_source");
    }

    @Test
    void liveStatsCountsEffectiveKeysAndReportsOrderedMissingIndexesOncePerRealConstraint() throws Exception {
        var root = stats.fkIndexCoverage(SCHEMA, "root_source");
        assertThat(root.foreignKeysTotal()).isEqualTo(2);
        assertThat(root.uncoveredCount()).isEqualTo(2);
        assertThat(root.uncovered()).extracting(entry -> entry.fkName(), entry -> entry.fkColumns(),
                        entry -> entry.referencedColumns(), entry -> entry.suggestedIndexColumns())
                .containsExactlyInAnyOrder(
                        tuple("root_fk", List.of("id_ref", "tenant_ref"), List.of("id", "tenant"), List.of("id_ref", "tenant_ref")),
                        tuple("independent_fk", List.of("id_ref", "tenant_ref"), List.of("id", "tenant"), List.of("id_ref", "tenant_ref")));
        var direct = stats.fkIndexCoverage(SCHEMA, "direct_source");
        assertThat(direct.foreignKeysTotal()).isEqualTo(1);
        assertThat(direct.uncoveredCount()).isZero();
        for (String source : List.of("source", "source_low", "source_low_a", "source_low_b", "source_high", "plain_source", "plain_source_low", "plain_source_high")) {
            var coverage = stats.fkIndexCoverage(SCHEMA, source);
            assertThat(coverage.foreignKeysTotal()).as(source).isEqualTo(1);
            assertThat(coverage.uncoveredCount()).as(source).isEqualTo(1);
        }
        var schema = stats.fkIndexCoverage(SCHEMA, null);
        assertThat(schema.foreignKeysTotal()).isEqualTo(11);
        assertThat(schema.uncoveredCount()).isEqualTo(10);
        SchemaContextService context = new SchemaContextService(metadata(new PassThroughStructureSnapshotStore()),
                stats, executor, DIALECT, null);
        assertThat(context.schemaLint(SCHEMA, "root_source", "fkWithoutIndex", 50, 100).findingCount()).isEqualTo(2);
        assertThat(context.schemaLint(SCHEMA, "direct_source", "fkWithoutIndex", 50, 100).findingCount()).isZero();
        var lint = new QueryLintService(new QueryAnalysisService(),
                metadata(new PassThroughStructureSnapshotStore()), stats);
        assertThat(lint.lint("SELECT id_ref FROM root_source", SCHEMA).warnings())
                .filteredOn(warning -> "fk_without_supporting_index".equals(warning.code())).hasSize(2);
        var graph = context.schemaGraph(SCHEMA, 50, null, null, 4);
        assertThat(graph.edges()).filteredOn(edge -> "root_source".equals(edge.fromTable()))
                .hasSize(2).allSatisfy(edge -> assertThat(edge.toTable()).isEqualTo("target"));
        assertThat(graph.edges()).filteredOn(edge -> "target_low_a".equals(edge.toTable()))
                .singleElement().satisfies(edge -> assertThat(edge.fromTable()).isEqualTo("direct_source"));
        assertThat(context.findJoinPaths(SCHEMA, "root_source", SCHEMA, "target_low_b",
                4, 25, 300, false).paths()).isEmpty();
    }

    @Test
    void sqliteSnapshotReopensRebuildsIdempotentlyAndDoesNotSilentlyRewriteOldData() throws Exception {
        DataSource catalog = CatalogTestSupport.temporaryCatalog();
        var mapper = new JsonConfig().jdbcMcpObjectMapper();
        SqliteStructureSnapshotStore store = new SqliteStructureSnapshotStore(catalog, mapper);
        MetadataService live = metadata(new PassThroughStructureSnapshotStore());
        TableDescription effective = live.describeTable(SCHEMA, "root_source");
        // Seed the shape an older snapshot could have persisted, including a target expansion.
        List<ForeignKey> legacyKeys = new ArrayList<>(effective.foreignKeys());
        legacyKeys.add(new ForeignKey("legacy_target_clone", List.of("id_ref", "tenant_ref"),
                SCHEMA, "target_low_a", List.of("id", "tenant")));
        TableDescription legacy = new TableDescription(effective.schema(), effective.name(), effective.type(),
                effective.remarks(), effective.columns(), effective.primaryKey(), effective.uniqueConstraints(),
                effective.indexes(), legacyKeys, effective.referencedBy(), effective.checkConstraints(), effective.triggers());
        store.saveAll(List.of(legacy));

        // A distinct DataSource and store reconnect to the same actual SQLite file.
        SQLiteDataSource reopenedDataSource = new SQLiteDataSource();
        reopenedDataSource.setUrl(((SQLiteDataSource) catalog).getUrl());
        SqliteStructureSnapshotStore reopened = new SqliteStructureSnapshotStore(reopenedDataSource, mapper);
        MetadataService cached = metadata(reopened);
        assertThat(cached.describeTable(SCHEMA, "root_source").foreignKeys()).isEqualTo(legacyKeys);
        assertThat(reopened.peekDescribeTable(SCHEMA, "root_source").foreignKeys()).isEqualTo(legacyKeys);

        assertThat(cached.rebuildStructureSnapshot(List.of(SCHEMA))).containsExactly(SCHEMA);
        Map<String, TableDescription> first = cached.describeTables(SCHEMA, TABLES);
        assertThat(first.get(SCHEMA + ".root_source").foreignKeys()).isEqualTo(effective.foreignKeys());
        for (String table : TABLES) {
            assertThat(first.get(SCHEMA + "." + table).foreignKeys()).as(table)
                    .isEqualTo(live.describeTable(SCHEMA, table).foreignKeys());
        }
        cached.rebuildStructureSnapshot(List.of(SCHEMA));
        SqliteStructureSnapshotStore secondReopen = new SqliteStructureSnapshotStore(reopenedDataSource, mapper);
        assertThat(metadata(secondReopen).describeTables(SCHEMA, TABLES)).isEqualTo(first);
        assertThat(secondReopen.snapshotInfo().coveredSchemas()).contains(SCHEMA);
        try (Connection connection = reopenedDataSource.getConnection();
             Statement statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT name, ordinal, column_name, ref_table, ref_column "
                     + "FROM snapshot_foreign_key WHERE schema='effective_fk' AND table_name='root_source' "
                     + "ORDER BY name, ordinal")) {
            List<List<Object>> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(List.of(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5)));
            }
            assertThat(rows).containsExactly(
                    List.of("independent_fk", 0, "id_ref", "target", "id"),
                    List.of("independent_fk", 1, "tenant_ref", "target", "tenant"),
                    List.of("root_fk", 0, "id_ref", "target", "id"),
                    List.of("root_fk", 1, "tenant_ref", "target", "tenant"));
        }
    }

    private static MetadataService metadata(StructureSnapshotStore store) {
        return new MetadataService(executor, DIALECT, properties, store);
    }

    private static List<IncomingForeignKey> incoming(TableDescription table) {
        return table.referencedBy().stream().map(Opaque::unwrap).toList();
    }

    private static long catalogCount(String predicate) throws Exception {
        try (Connection connection = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
             Statement statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT count(*) FROM pg_constraint c "
                     + "LEFT JOIN pg_constraint p ON p.oid=c.conparentid "
                     + "WHERE c.connamespace='effective_fk'::regnamespace AND (" + predicate + ")")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void admin(String... commands) throws Exception {
        try (Connection connection = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
             Statement statement = connection.createStatement()) {
            for (String command : commands) statement.execute(command);
        }
    }
}
