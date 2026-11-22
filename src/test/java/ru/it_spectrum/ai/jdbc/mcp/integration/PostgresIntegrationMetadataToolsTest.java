package ru.it_spectrum.ai.jdbc.mcp.integration;

import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import ru.it_spectrum.ai.jdbc.mcp.config.DataSourceConfig;
import ru.it_spectrum.ai.jdbc.mcp.config.DatabaseKind;
import ru.it_spectrum.ai.jdbc.mcp.config.JdbcProperties;
import ru.it_spectrum.ai.jdbc.mcp.config.JsonConfig;
import ru.it_spectrum.ai.jdbc.mcp.dialect.PostgresDialect;
import ru.it_spectrum.ai.jdbc.mcp.dialect.SqlDialect;
import ru.it_spectrum.ai.jdbc.mcp.metadata.MetadataService;
import ru.it_spectrum.ai.jdbc.mcp.metadata.SqliteStructureSnapshotStore;
import ru.it_spectrum.ai.jdbc.mcp.model.metadata.Column;
import ru.it_spectrum.ai.jdbc.mcp.model.metadata.TableDescription;
import ru.it_spectrum.ai.jdbc.mcp.sql.ReadOnlyGuard;
import ru.it_spectrum.ai.jdbc.mcp.sql.SqlExecutor;
import ru.it_spectrum.ai.jdbc.mcp.usage.CatalogTestSupport;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@Tag("integration")
class PostgresIntegrationMetadataToolsTest extends AbstractPostgresToolsIntegrationTest {

    @Test
    void listsSchemasAndTables() {
        assertThat(textValues(array(metadataTools().listSchemas(connection(), false).schemas()))).contains("public");

        ArrayNode tables = array(metadataTools().listTables(connection(), "public", "%", null).tables());
        assertThat(findByField(tables, "name", "customers")).isNotNull();
        assertThat(findByField(tables, "name", "v_customer_totals")).isNotNull();
    }

    @Test
    void describesTableAndViewDefinition() {
        ObjectNode table = object(metadataTools().describeTable(connection(), "public", "orders"));
        assertThat(field(table, "name").asText()).isEqualTo("orders");
        assertThat(findByField((ArrayNode) field(table, "columns"), "name", "customer_id")).isNotNull();
        assertThat(field(field(table, "primaryKey"), "name").asText()).isEqualTo("orders_pkey");
        assertThat(findByField((ArrayNode) field(table, "checkConstraints"),
                "name", "orders_total_nonnegative")).isNotNull();

        String viewDefinition = metadataTools().getViewDefinition(connection(), "public", "v_customer_totals");
        assertThat(viewDefinition).containsIgnoringCase("FROM customers");

        ObjectNode events = object(metadataTools().describeTable(connection(), "public", "events"));
        ObjectNode statusCheckValues = (ObjectNode) findByField(
                (ArrayNode) field(events, "checkConstraints"), "name", "events_status_check");
        assertThat(textValues((ArrayNode) field(statusCheckValues, "allowedValues")))
                .containsExactly("OK", "FAIL");
    }

    @Test
    void exposesConstraintsAndTriggersViaDescribeTable() {
        ObjectNode orders = object(metadataTools().describeTable(connection(), "public", "orders"));
        ArrayNode checkConstraints = (ArrayNode) field(orders, "checkConstraints");
        ObjectNode check = (ObjectNode) findByField(checkConstraints, "name", "orders_total_nonnegative");
        assertThat(check).isNotNull();
        assertThat(field(check, "definition").asText()).contains("total >= 0");

        ObjectNode events = object(metadataTools().describeTable(connection(), "public", "events"));
        ArrayNode eventChecks = (ArrayNode) field(events, "checkConstraints");
        ObjectNode statusCheck = (ObjectNode) findByField(eventChecks, "name", "events_status_check");
        assertThat(statusCheck).isNotNull();
        assertThat(textValues((ArrayNode) field(statusCheck, "columns")))
                .anySatisfy(c -> assertThat(c).isEqualToIgnoringCase("status"));
        assertThat(textValues((ArrayNode) field(statusCheck, "allowedValues")))
                .containsExactly("OK", "FAIL");

        ObjectNode customerNotes = object(metadataTools().describeTable(connection(), "public", "customer_notes"));
        ArrayNode triggers = (ArrayNode) field(customerNotes, "triggers");
        ObjectNode trigger = (ObjectNode) findByField(triggers, "name", "customer_notes_touch_trg");
        assertThat(trigger).isNotNull();
        assertThat(field(trigger, "timing").asText()).isEqualTo("BEFORE");
        assertThat(textValues((ArrayNode) field(trigger, "events"))).contains("INSERT", "UPDATE");

        String definition = metadataTools().getTriggerDefinition(connection(),
                "public", "customer_notes", "customer_notes_touch_trg");
        assertThat(definition).contains("customer_notes_touch_trg");
    }

    @Test
    void listsRoutinesSequencesAndSearchResults() {
        ArrayNode routines = array(metadataTools().listRoutines(connection(), "public", "customer_count%").routines());
        ObjectNode routine = (ObjectNode) findByField(routines, "name", "customer_count_fn");
        assertThat(routine).isNotNull();
        assertThat(field(routine, "type").asText()).isEqualTo("FUNCTION");

        String source = metadataTools().getRoutineDefinition(connection(), "public", "customer_count_fn");
        assertThat(source).contains("COUNT(*)").contains("customers");

        ArrayNode sequences = array(metadataTools().listSequences(connection(), "public").sequences());
        assertThat(findByField(sequences, "name", "audit_seq")).isNotNull();

        ArrayNode search = array(metadataTools().searchObjects(connection(), "customer").objects());
        assertThat(findByField(search, "name", "customers")).isNotNull();
        assertThat(findByField(search, "name", "v_customer_totals")).isNotNull();
    }

    @Test
    void inheritsViewAndMaterializedViewColumnCommentsFromBaseOrigins() {
        var viewCols = metadataTools().describeTable(connection(), "public", "v_order_comments").columns();
        assertThat(viewCols).extracting(Column::name, Column::remarks)
                .containsExactly(
                        tuple("id", "Order identifier"),
                        tuple("customer_id", "Order customer reference"),
                        tuple("note", "Note attached to the order"),
                        tuple("buyer_id", "Order customer reference"),
                        tuple("gross_total", null));

        var nestedCols = metadataTools().describeTable(connection(), "public", "v_order_comments_nested").columns();
        assertThat(nestedCols).extracting(Column::name, Column::remarks)
                .containsExactly(
                        tuple("order_id", "Order identifier"),
                        tuple("note", "Note attached to the order"),
                        tuple("buyer_id", "Order customer reference"),
                        tuple("gross_total", null));

        var matViewCols = metadataTools().describeTable(connection(), "public", "mv_customer_summary").columns();
        assertThat(matViewCols).extracting(Column::name, Column::remarks)
                .containsExactly(
                        tuple("customer_id", "Customer identifier"),
                        tuple("name", "Customer name"),
                        tuple("order_count", null));

        var totalsCols = metadataTools().describeTable(connection(), "public", "v_customer_totals").columns();
        assertThat(totalsCols).extracting(Column::name, Column::remarks)
                .containsExactly(
                        tuple("id", "Customer identifier"),
                        tuple("name", "Customer name"),
                        tuple("total", null));
    }

    @Test
    void batchDescribesMultipleViewsAndDegradesGracefullyWhenSourceIsInaccessible() throws Exception {
        var pg = postgresContainer();
        String restrictedUser = "restricted_meta_reader";
        try (Connection admin = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             Statement stmt = admin.createStatement()) {
            stmt.execute("DROP SCHEMA IF EXISTS secret_src CASCADE");
            stmt.execute("CREATE SCHEMA secret_src");
            stmt.execute("CREATE TABLE secret_src.hidden_items (id INT PRIMARY KEY, secret_code TEXT)");
            stmt.execute("COMMENT ON COLUMN secret_src.hidden_items.secret_code IS 'Top secret code'");
            stmt.execute("CREATE OR REPLACE VIEW public.v_broken_secret AS SELECT id, secret_code FROM secret_src.hidden_items");
            stmt.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + restrictedUser + "') THEN "
                    + "CREATE USER " + restrictedUser + " WITH PASSWORD 'secret'; END IF; END $$");
            stmt.execute("GRANT USAGE ON SCHEMA public TO " + restrictedUser);
            stmt.execute("GRANT SELECT ON public.customers, public.orders, public.customer_notes, "
                    + "public.v_order_comments, public.v_order_comments_nested, public.v_customer_totals, "
                    + "public.mv_customer_summary, public.v_broken_secret TO " + restrictedUser);
            stmt.execute("REVOKE ALL ON SCHEMA secret_src FROM " + restrictedUser);
            stmt.execute("REVOKE ALL ON ALL TABLES IN SCHEMA secret_src FROM " + restrictedUser);
        }

        JdbcProperties restrictedProps = new JdbcProperties(
                pg.getJdbcUrl(), restrictedUser, "secret",
                "public", 10, 1000, 100, "strict", 2, 0, 10_000, 5_000, 60_000);
        var restrictedPool = DataSourceConfig.createDataSource(
                restrictedProps, DatabaseKind.POSTGRESQL, "pg-restricted");
        try {
            SqlDialect dialect = new PostgresDialect();
            SqlExecutor executor = new SqlExecutor(
                    restrictedPool, dialect, restrictedProps, new ReadOnlyGuard(restrictedProps));
            SqliteStructureSnapshotStore snapshotStore = new SqliteStructureSnapshotStore(
                    CatalogTestSupport.temporaryCatalog(), new JsonConfig().jdbcMcpObjectMapper());
            MetadataService service = new MetadataService(
                    executor, dialect, restrictedProps, snapshotStore);

            Map<String, TableDescription> batchDescribed = service.describeTables(
                    "public",
                    List.of("v_broken_secret", "v_order_comments", "v_order_comments_nested", "mv_customer_summary"));

            TableDescription broken = batchDescribed.get("public.v_broken_secret");
            assertThat(broken).isNotNull();
            assertThat(broken.columns()).extracting(Column::name, Column::remarks)
                    .containsExactly(tuple("id", null), tuple("secret_code", null));

            TableDescription orderComments = batchDescribed.get("public.v_order_comments");
            assertThat(orderComments).isNotNull();
            assertThat(orderComments.columns()).extracting(Column::name, Column::remarks)
                    .containsExactly(
                            tuple("id", "Order identifier"),
                            tuple("customer_id", "Order customer reference"),
                            tuple("note", "Note attached to the order"),
                            tuple("buyer_id", "Order customer reference"),
                            tuple("gross_total", null));

            TableDescription nested = batchDescribed.get("public.v_order_comments_nested");
            assertThat(nested).isNotNull();
            assertThat(nested.columns()).extracting(Column::name, Column::remarks)
                    .containsExactly(
                            tuple("order_id", "Order identifier"),
                            tuple("note", "Note attached to the order"),
                            tuple("buyer_id", "Order customer reference"),
                            tuple("gross_total", null));

            TableDescription cachedNested = snapshotStore.peekDescribeTable("public", "v_order_comments_nested");
            assertThat(cachedNested).isNotNull();
            assertThat(cachedNested.columns()).extracting(Column::name, Column::remarks)
                    .containsExactly(
                            tuple("order_id", "Order identifier"),
                            tuple("note", "Note attached to the order"),
                            tuple("buyer_id", "Order customer reference"),
                            tuple("gross_total", null));

            SqliteStructureSnapshotStore rebuiltStore = new SqliteStructureSnapshotStore(
                    CatalogTestSupport.temporaryCatalog(), new JsonConfig().jdbcMcpObjectMapper());
            MetadataService rebuiltService = new MetadataService(
                    executor, dialect, restrictedProps, rebuiltStore);
            assertThat(rebuiltService.rebuildStructureSnapshot(List.of("public"))).containsExactly("public");

            TableDescription rebuiltMatView = rebuiltStore.peekDescribeTable("public", "mv_customer_summary");
            assertThat(rebuiltMatView).isNotNull();
            assertThat(rebuiltMatView.columns()).extracting(Column::name, Column::remarks)
                    .containsExactly(
                            tuple("customer_id", "Customer identifier"),
                            tuple("name", "Customer name"),
                            tuple("order_count", null));
        } finally {
            restrictedPool.close();
            try (Connection admin = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                 Statement stmt = admin.createStatement()) {
                stmt.execute("DROP VIEW IF EXISTS public.v_broken_secret");
                stmt.execute("DROP SCHEMA IF EXISTS secret_src CASCADE");
            }
        }
    }

    @Test
    void anUnknownTableIsNotFoundRatherThanAnEmptyDescription() {
        assertUnknownTableIsNotFound("orders", "no_such_table");
    }
}
