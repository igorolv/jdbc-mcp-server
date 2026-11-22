package ru.it_spectrum.ai.jdbc.mcp.dialect;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OracleColumnMetadataTimeoutTest {

    @Test
    void bulkColumnQueryUsesCallerProvidedTimeoutForEachBatch() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString(), eq(ResultSet.TYPE_FORWARD_ONLY),
                eq(ResultSet.CONCUR_READ_ONLY))).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(false);

        Set<String> tableNames = IntStream.rangeClosed(1, 1_001)
                .mapToObj(i -> "T" + i)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        assertThat(new OracleDialect().readColumnsForTables(connection, "SSV", tableNames, 300, 120)).isEmpty();

        verify(statement, times(2)).setQueryTimeout(300);
        verify(statement, times(2)).setFetchSize(120);
        verify(statement, times(2)).setString(1, "SSV");
        verify(statement).setString(2, "T1");
        verify(statement).setString(1_001, "T1000");
        verify(statement).setString(2, "T1001");
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, times(2)).prepareStatement(sql.capture(),
                eq(ResultSet.TYPE_FORWARD_ONLY), eq(ResultSet.CONCUR_READ_ONLY));
        assertThat(sql.getAllValues()).allSatisfy(query -> assertThat(query)
                        .containsIgnoringCase("from all_tab_columns where owner =")
                        .contains("DBMS_ASSERT.ENQUOTE_LITERAL(REPLACE(c.owner")
                        .doesNotContainIgnoringCase("from user_tab_columns"))
                .extracting(query -> query.chars().filter(ch -> ch == '?').count())
                .containsExactly(1_001L, 2L);
    }

}
