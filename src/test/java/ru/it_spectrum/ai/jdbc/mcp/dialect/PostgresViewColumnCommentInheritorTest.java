package ru.it_spectrum.ai.jdbc.mcp.dialect;

import org.junit.jupiter.api.Test;
import org.postgresql.PGResultSetMetaData;
import ru.it_spectrum.ai.jdbc.mcp.model.metadata.Column;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class PostgresViewColumnCommentInheritorTest {

    @Test
    void splitsBatchesWhenColumnCountOrSqlLengthExceedsBounds() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement metadataStmt = mock(PreparedStatement.class);
        ResultSet metadataRs = mock(ResultSet.class);
        when(connection.prepareStatement(contains("pg_get_viewdef"),
                eq(ResultSet.TYPE_FORWARD_ONLY), eq(ResultSet.CONCUR_READ_ONLY)))
                .thenReturn(metadataStmt);
        when(metadataStmt.executeQuery()).thenReturn(metadataRs);

        when(metadataRs.next()).thenReturn(true, true, true, true, false, true, false);
        when(metadataRs.getString("schema")).thenReturn("public", "public", "public", "public", "public");
        when(metadataRs.getString("table_name")).thenReturn("v1", "v1", "v2", "v2", "base_t");
        when(metadataRs.getString("relkind")).thenReturn("v", "v", "v", "v", "r");
        when(metadataRs.getString("view_def")).thenReturn(
                "SELECT a, b FROM public.base_t;",
                "SELECT a, b FROM public.base_t;",
                "SELECT a, b FROM public.base_t;",
                "SELECT a, b FROM public.base_t;",
                null);
        when(metadataRs.getString("column_name")).thenReturn("a", "b", "a", "b", "a");
        when(metadataRs.getString("comment")).thenReturn(null, null, null, null, "Base column A");

        PreparedStatement describeStmt = mock(PreparedStatement.class);
        ResultSetMetaData rsmd = mock(ResultSetMetaData.class,
                withSettings().extraInterfaces(PGResultSetMetaData.class));
        PGResultSetMetaData pgMeta = (PGResultSetMetaData) rsmd;
        when(connection.prepareStatement(eq("SELECT a, b FROM public.base_t"))).thenReturn(describeStmt);
        when(describeStmt.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(2);
        when(rsmd.isWrapperFor(PGResultSetMetaData.class)).thenReturn(true);
        when(rsmd.unwrap(PGResultSetMetaData.class)).thenReturn(pgMeta);
        when(pgMeta.getBaseSchemaName(1)).thenReturn("public");
        when(pgMeta.getBaseTableName(1)).thenReturn("base_t");
        when(pgMeta.getBaseColumnName(1)).thenReturn("a");
        when(pgMeta.getBaseSchemaName(2)).thenReturn("public");
        when(pgMeta.getBaseTableName(2)).thenReturn("base_t");
        when(pgMeta.getBaseColumnName(2)).thenReturn("b");

        // Max 3 columns per batch forces v1 (2 cols) and v2 (2 cols) into separate batches.
        PostgresViewColumnCommentInheritor inheritor = new PostgresViewColumnCommentInheritor(3, 10_000, 4);
        Map<String, List<Column>> input = new LinkedHashMap<>();
        input.put("v1", List.of(
                new Column("a", 1, "int4", 10, 0, true, null, null, null),
                new Column("b", 2, "text", 255, null, true, null, "Explicit B", null)));
        input.put("v2", List.of(
                new Column("a", 1, "int4", 10, 0, true, null, null, null),
                new Column("b", 2, "text", 255, null, true, null, null, null)));

        Map<String, List<Column>> enriched = inheritor.enrich(connection, "public", input, 15, 100);

        assertThat(enriched.get("v1")).extracting(Column::name, Column::remarks)
                .containsExactly(tuple("a", "Base column A"), tuple("b", "Explicit B"));
        assertThat(enriched.get("v2")).extracting(Column::name, Column::remarks)
                .containsExactly(tuple("a", "Base column A"), tuple("b", null));
        verify(metadataStmt, org.mockito.Mockito.times(2)).setQueryTimeout(15);
    }

    @Test
    void stopsOnCyclicViewLineageWithoutInfiniteLoop() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement metadataStmt = mock(PreparedStatement.class);
        ResultSet metadataRs = mock(ResultSet.class);
        when(connection.prepareStatement(contains("pg_get_viewdef"),
                eq(ResultSet.TYPE_FORWARD_ONLY), eq(ResultSet.CONCUR_READ_ONLY)))
                .thenReturn(metadataStmt);
        when(metadataStmt.executeQuery()).thenReturn(metadataRs);

        when(metadataRs.next()).thenReturn(true, false, true, false);
        when(metadataRs.getString("schema")).thenReturn("public", "public");
        when(metadataRs.getString("table_name")).thenReturn("v_cycle_a", "v_cycle_b");
        when(metadataRs.getString("relkind")).thenReturn("v", "v");
        when(metadataRs.getString("view_def")).thenReturn("SELECT x FROM v_cycle_b", "SELECT x FROM v_cycle_a");
        when(metadataRs.getString("column_name")).thenReturn("x", "x");
        when(metadataRs.getString("comment")).thenReturn(null, (String) null);

        PreparedStatement stmtA = mock(PreparedStatement.class);
        PreparedStatement stmtB = mock(PreparedStatement.class);
        ResultSetMetaData rsmdA = mock(ResultSetMetaData.class,
                withSettings().extraInterfaces(PGResultSetMetaData.class));
        ResultSetMetaData rsmdB = mock(ResultSetMetaData.class,
                withSettings().extraInterfaces(PGResultSetMetaData.class));
        PGResultSetMetaData pgMetaA = (PGResultSetMetaData) rsmdA;
        PGResultSetMetaData pgMetaB = (PGResultSetMetaData) rsmdB;

        when(connection.prepareStatement("SELECT x FROM v_cycle_b")).thenReturn(stmtA);
        when(stmtA.getMetaData()).thenReturn(rsmdA);
        when(rsmdA.getColumnCount()).thenReturn(1);
        when(rsmdA.isWrapperFor(PGResultSetMetaData.class)).thenReturn(true);
        when(rsmdA.unwrap(PGResultSetMetaData.class)).thenReturn(pgMetaA);
        when(pgMetaA.getBaseSchemaName(1)).thenReturn("public");
        when(pgMetaA.getBaseTableName(1)).thenReturn("v_cycle_b");
        when(pgMetaA.getBaseColumnName(1)).thenReturn("x");

        when(connection.prepareStatement("SELECT x FROM v_cycle_a")).thenReturn(stmtB);
        when(stmtB.getMetaData()).thenReturn(rsmdB);
        when(rsmdB.getColumnCount()).thenReturn(1);
        when(rsmdB.isWrapperFor(PGResultSetMetaData.class)).thenReturn(true);
        when(rsmdB.unwrap(PGResultSetMetaData.class)).thenReturn(pgMetaB);
        when(pgMetaB.getBaseSchemaName(1)).thenReturn("public");
        when(pgMetaB.getBaseTableName(1)).thenReturn("v_cycle_a");
        when(pgMetaB.getBaseColumnName(1)).thenReturn("x");

        PostgresViewColumnCommentInheritor inheritor = new PostgresViewColumnCommentInheritor(100, 10_000, 5);
        Map<String, List<Column>> input = Map.of(
                "v_cycle_a", List.of(new Column("x", 1, "int4", 10, 0, true, null, null, null)));

        Map<String, List<Column>> enriched = inheritor.enrich(connection, "public", input, 10, 50);
        assertThat(enriched.get("v_cycle_a")).extracting(Column::name, Column::remarks)
                .containsExactly(tuple("x", null));
    }

    @Test
    void leavesColumnsUntouchedWhenMetadataQueryFails() throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.prepareStatement(anyString(), anyInt(), anyInt()))
                .thenThrow(new SQLException("catalog unavailable"));

        PostgresViewColumnCommentInheritor inheritor = new PostgresViewColumnCommentInheritor();
        List<Column> cols = List.of(new Column("id", 1, "int4", 10, 0, false, null, null, null));
        Map<String, List<Column>> input = Map.of("v_test", cols);

        Map<String, List<Column>> result = inheritor.enrich(connection, "public", input, 10, 50);
        assertThat(result.get("v_test")).isEqualTo(cols);
    }
}
