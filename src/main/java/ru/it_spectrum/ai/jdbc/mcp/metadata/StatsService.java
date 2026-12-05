package ru.it_spectrum.ai.jdbc.mcp.metadata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import ru.it_spectrum.ai.jdbc.mcp.config.JdbcProperties;
import ru.it_spectrum.ai.jdbc.mcp.dialect.SqlDialect;
import ru.it_spectrum.ai.jdbc.mcp.model.stats.FkIndexCoverage;
import ru.it_spectrum.ai.jdbc.mcp.model.stats.IndexStats;
import ru.it_spectrum.ai.jdbc.mcp.model.stats.RedundantIndexes;
import ru.it_spectrum.ai.jdbc.mcp.model.stats.TableStats;
import ru.it_spectrum.ai.jdbc.mcp.model.stats.UnusedIndexes;
import ru.it_spectrum.ai.jdbc.mcp.sql.QueryResult;
import ru.it_spectrum.ai.jdbc.mcp.sql.SqlExecutor;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Object-level statistics aggregation. Wraps dialect-specific queries and does Java-side
 * set math for analyses that are independent of the storage engine:
 * <ul>
 *     <li>{@code fkIndexCoverage} — foreign keys that lack a supporting index on the child side;</li>
 *     <li>{@code redundantIndexes} — indexes whose column list is a strict prefix of another one;</li>
 *     <li>{@code unusedIndexes} — indexes with zero recorded scans (PG exposes this directly).</li>
 * </ul>
 */
@Service
public class StatsService {

    private static final Logger log = LoggerFactory.getLogger(StatsService.class);

    private static final Pattern SIMPLE_IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]*");

    private final SqlExecutor executor;
    private final SqlDialect dialect;
    private final JdbcProperties properties;
    private final SchemaResolver schemaResolver;

    public StatsService(SqlExecutor executor, SqlDialect dialect, JdbcProperties properties) {
        this(executor, dialect, properties, new SchemaResolver(properties, executor, dialect));
    }

    @Autowired
    public StatsService(SqlExecutor executor, SqlDialect dialect, JdbcProperties properties,
                        SchemaResolver schemaResolver) {
        this.executor = executor;
        this.dialect = dialect;
        this.properties = properties;
        this.schemaResolver = schemaResolver;
    }

    // ---------------- tableStats ----------------

    public TableStats tableStats(String schema, String table) throws SQLException {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("table must be provided");
        }
        String effectiveSchema = resolveSchema(schema);
        if (dialect.tableStatsQuery() == null) {
            return tableStatsFromMetadata(effectiveSchema, table);
        }
        QueryResult r = executor.queryInternal(dialect.tableStatsQuery(),
                List.of(effectiveSchema == null ? "" : effectiveSchema, table), 1);
        if (r.rows().isEmpty()) {
            return TableStats.notFound(effectiveSchema, table);
        }
        Map<String, Object> row = r.rows().getFirst();
        if (getCI(row, "estimated_rows") == null && !dialect.plannerRowEstimates()) {
            // Engines without planner statistics (SQLite; Firebird tables without a unique index)
            // answer with an exact count, like their selectivity estimates.
            row = new LinkedHashMap<>(row);
            row.put("estimated_rows", exactRowCount(effectiveSchema, table));
        }
        Object segmentBytes = null;
        String segmentBytesError = null;

        // On Oracle, enrich with a best-effort segment size lookup. Requires DBA_SEGMENTS privilege.
        String segQuery = dialect.segmentSizeQuery();
        if (segQuery != null) {
            try {
                QueryResult seg = executor.queryInternal(segQuery,
                        List.of(effectiveSchema == null ? "" : effectiveSchema, table), 1);
                if (!seg.rows().isEmpty()) {
                    segmentBytes = seg.rows().getFirst().get(seg.columns().getFirst());
                }
            } catch (SQLException e) {
                log.debug("segmentSizeQuery failed (likely missing DBA_SEGMENTS privilege): {}",
                        e.getMessage());
                segmentBytesError = e.getMessage();
            }
        }
        return tableStatsFromRow(row, segmentBytes, segmentBytesError);
    }

    /**
     * For dialects without statistics SQL: the table's type from {@link DatabaseMetaData#getTables},
     * and its row count from the driver's table statistic ({@code getIndexInfo}, approximate) when it
     * reports one — otherwise from an exact {@code COUNT(*)}, which scans the table.
     */
    private TableStats tableStatsFromMetadata(String schema, String table) throws SQLException {
        if (!SIMPLE_IDENT.matcher(table).matches()) {
            throw new IllegalArgumentException("Illegal table name: '" + table + "'");
        }
        Map<String, Object> row = executor.withConnection(conn -> {
            DatabaseMetaData md = conn.getMetaData();
            String type;
            try (ResultSet rs = md.getTables(null, schema, table, null)) {
                if (!rs.next()) return null;
                type = rs.getString("TABLE_TYPE");
            }
            Long rows = null;
            try (ResultSet rs = md.getIndexInfo(null, schema, table, false, true)) {
                while (rs.next()) {
                    if (rs.getShort("TYPE") == DatabaseMetaData.tableIndexStatistic) {
                        long cardinality = rs.getLong("CARDINALITY");
                        if (cardinality > 0) rows = cardinality;
                    }
                }
            } catch (SQLException ignored) {
                // no statistics from this driver; counted below
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schema", schema);
            out.put("table_name", table);
            out.put("relkind", type);
            out.put("estimated_rows", rows);
            return out;
        });
        if (row == null) {
            return TableStats.notFound(schema, table);
        }
        if (row.get("estimated_rows") == null) {
            row.put("estimated_rows", exactRowCount(schema, table));
        }
        return tableStatsFromRow(row, null, null);
    }

    /** {@code COUNT(*)} through the read-only guard: it scans the table, bounded by the query timeout. */
    private Object exactRowCount(String schema, String table) throws SQLException {
        if (!SIMPLE_IDENT.matcher(table).matches()) {
            throw new IllegalArgumentException("Illegal table name: '" + table + "'");
        }
        QueryResult count = executor.query("SELECT COUNT(*) AS counted_rows FROM "
                + dialect.qualify(schema, table), List.of(), 1, null);
        return count.rows().isEmpty() ? null : getCI(count.rows().getFirst(), "counted_rows");
    }

    private TableStats tableStatsFromRow(Map<String, Object> row, Object segmentBytes,
                                         String segmentBytesError) {
        return new TableStats(
                strOrNull(getCI(row, "schema")),
                strOrNull(getCI(row, "table_name")),
                true,
                getCI(row, "relkind"),
                getCI(row, "estimated_rows"),
                getCI(row, "total_size_bytes"),
                getCI(row, "table_size_bytes"),
                getCI(row, "indexes_size_bytes"),
                getCI(row, "toast_size_bytes"),
                getCI(row, "live_tuples"),
                getCI(row, "dead_tuples"),
                getCI(row, "dead_tuple_pct"),
                getCI(row, "seq_scan"),
                getCI(row, "seq_tup_read"),
                getCI(row, "idx_scan"),
                getCI(row, "idx_tup_fetch"),
                getCI(row, "tup_ins"),
                getCI(row, "tup_upd"),
                getCI(row, "tup_del"),
                getCI(row, "last_vacuum"),
                getCI(row, "last_autovacuum"),
                getCI(row, "last_analyze"),
                getCI(row, "last_autoanalyze"),
                getCI(row, "blocks"),
                getCI(row, "empty_blocks"),
                getCI(row, "avg_row_len"),
                getCI(row, "chain_count"),
                getCI(row, "last_analyzed"),
                getCI(row, "sample_size"),
                getCI(row, "partitioned"),
                getCI(row, "temporary"),
                getCI(row, "global_stats"),
                getCI(row, "user_stats"),
                getCI(row, "compression"),
                getCI(row, "create_date"),
                getCI(row, "modify_date"),
                getCI(row, "is_memory_optimized"),
                getCI(row, "temporal_type_desc"),
                getCI(row, "is_filetable"),
                segmentBytes,
                segmentBytesError,
                null);
    }

    // ---------------- indexStats ----------------

    /** Raw per-index rows. {@code table} is optional --- {@code null} means all indexes in the schema. */
    public IndexStats indexStats(String schema, String table) throws SQLException {
        String effectiveSchema = resolveSchema(schema);
        String t = (table == null || table.isBlank()) ? null : table;
        if (dialect.indexStatsQuery() == null) {
            return indexStatsFromMetadata(effectiveSchema, t);
        }
        QueryResult r = executor.queryInternal(dialect.indexStatsQuery(),
                Arrays.asList(effectiveSchema == null ? "" : effectiveSchema, t, t), 5_000);
        List<IndexStats.IndexStatsRow> rows = new ArrayList<>();
        for (Map<String, Object> row : r.rows()) {
            List<String> columns = splitColumns(getCI(row, "columns"));
            rows.add(new IndexStats.IndexStatsRow(
                    strOrNull(getCI(row, "schema")),
                    strOrNull(getCI(row, "table_name")),
                    strOrNull(getCI(row, "index_name")),
                    strOrNull(getCI(row, "index_type")),
                    toBool(getCI(row, "is_unique")),
                    toBool(getCI(row, "is_primary")),
                    columns,
                    toLong(getCI(row, "size_bytes")),
                    toLongNull(getCI(row, "idx_scans")),
                    toLongNull(getCI(row, "idx_tup_read")),
                    toLongNull(getCI(row, "idx_tup_fetch")),
                    toLongNull(getCI(row, "distinct_keys")),
                    toLongNull(getCI(row, "clustering_factor")),
                    toIntNull(getCI(row, "blevel")),
                    toLongNull(getCI(row, "leaf_blocks")),
                    strOrNull(getCI(row, "last_analyzed"))
            ));
        }
        return new IndexStats(rows);
    }

    /**
     * For dialects without index statistics SQL: {@link DatabaseMetaData#getIndexInfo} per table,
     * with the driver's cardinality as {@code distinct_keys} where it reports one. There are no
     * sizes or usage counters. Without {@code table}, every table in the schema is read.
     */
    private IndexStats indexStatsFromMetadata(String schema, String table) throws SQLException {
        return executor.withConnection(conn -> {
            DatabaseMetaData md = conn.getMetaData();
            List<String> tables = new ArrayList<>();
            if (table != null) {
                tables.add(table);
            } else {
                try (ResultSet rs = md.getTables(null, schema, "%", new String[]{"TABLE"})) {
                    while (rs.next()) tables.add(rs.getString("TABLE_NAME"));
                }
            }
            List<IndexStats.IndexStatsRow> rows = new ArrayList<>();
            for (String t : tables) {
                rows.addAll(indexRowsFromMetadata(md, schema, t));
            }
            return new IndexStats(rows);
        });
    }

    private List<IndexStats.IndexStatsRow> indexRowsFromMetadata(DatabaseMetaData md, String schema,
                                                               String table) throws SQLException {
        String pkName = null;
        Map<Short, String> pkBySeq = new TreeMap<>();
        try (ResultSet rs = md.getPrimaryKeys(null, schema, table)) {
            while (rs.next()) {
                pkName = rs.getString("PK_NAME");
                pkBySeq.put(rs.getShort("KEY_SEQ"), rs.getString("COLUMN_NAME"));
            }
        }
        List<String> pkColumns = new ArrayList<>(pkBySeq.values());

        record Pending(String type, boolean unique, Long cardinality, List<String> columns) {}
        Map<String, Pending> byName = new LinkedHashMap<>();
        try (ResultSet rs = md.getIndexInfo(null, schema, table, false, true)) {
            while (rs.next()) {
                short type = rs.getShort("TYPE");
                String name = rs.getString("INDEX_NAME");
                if (type == DatabaseMetaData.tableIndexStatistic || name == null) continue;
                Pending p = byName.get(name);
                if (p == null) {
                    long cardinality = rs.getLong("CARDINALITY");
                    p = new Pending(indexType(type), !rs.getBoolean("NON_UNIQUE"),
                            cardinality > 0 ? cardinality : null, new ArrayList<>());
                    byName.put(name, p);
                }
                String column = rs.getString("COLUMN_NAME");
                if (column != null) p.columns().add(column);
            }
        }
        List<IndexStats.IndexStatsRow> rows = new ArrayList<>();
        for (Map.Entry<String, Pending> e : byName.entrySet()) {
            Pending p = e.getValue();
            boolean primary = e.getKey().equals(pkName)
                    || p.unique() && !pkColumns.isEmpty() && p.columns().equals(pkColumns);
            rows.add(new IndexStats.IndexStatsRow(schema, table, e.getKey(), p.type(),
                    p.unique(), primary, p.columns(), 0L, null, null, null,
                    p.cardinality(), null, null, null, null));
        }
        return rows;
    }

    private static String indexType(short jdbcType) {
        return switch (jdbcType) {
            case DatabaseMetaData.tableIndexClustered -> "CLUSTERED";
            case DatabaseMetaData.tableIndexHashed -> "HASHED";
            default -> "OTHER";
        };
    }

    // ---------------- unusedIndexes ----------------

    /**
     * Indexes with {@code idx_scans = 0} (or equivalent). PK / UNIQUE-backing indexes are skipped
     * since dropping them would break the constraint.
     *
     * <p>On PostgreSQL {@code idx_scan} comes from {@code pg_stat_user_indexes} --- note that the
     * counter is cumulative since the last stats reset and across all backends; an index "never
     * scanned" is only a strong hint if the database has been running the real workload long
     * enough. On Oracle the information is not exposed by {@code ALL_INDEXES}, so this tool
     * reports a diagnostic note instead of a list.
     */
    public UnusedIndexes unusedIndexes(String schema, Long minSizeBytes) throws SQLException {
        String unsupportedReason = dialect.unusedIndexesUnsupportedReason();
        if (unsupportedReason != null) {
            return new UnusedIndexes(false, unsupportedReason, null, 0, List.of());
        }
        IndexStats idx = indexStats(schema, null);
        List<UnusedIndexes.UnusedIndexEntry> unused = new ArrayList<>();
        for (IndexStats.IndexStatsRow row : idx.indexes()) {
            long scans = row.idxScans() == null ? 0 : row.idxScans();
            boolean primary = row.isPrimary();
            boolean unique  = row.isUnique();
            if (scans != 0) continue;
            if (primary || unique) continue;
            long size = row.sizeBytes();
            if (minSizeBytes != null && size < minSizeBytes) continue;
            unused.add(new UnusedIndexes.UnusedIndexEntry(
                    row.schema(),
                    row.table(),
                    row.indexName(),
                    String.join(", ", row.columns()),
                    size,
                    row.indexType()));
        }
        unused.sort((a, b) -> Long.compare(b.sizeBytes(), a.sizeBytes()));
        return new UnusedIndexes(true, null, resolveSchema(schema), unused.size(), unused);
    }

    // ---------------- redundantIndexes ----------------

    /**
     * Finds indexes whose leading-column list is a strict prefix of another index on the same table.
     * The shorter index is a candidate for removal --- the longer one already covers lookups on the
     * shared leading columns.
     *
     * <p>Rules:
     * <ul>
     *     <li>both indexes must be on the same {@code (schema, table)};</li>
     *     <li>shadowed index must be non-unique (dropping a UNIQUE index loses the constraint);</li>
     *     <li>index types must match (e.g. we don't claim a {@code gin} shadows a {@code btree});</li>
     *     <li>prefix match is strict --- equal column lists are not reported (caller can pick either).</li>
     * </ul>
     */
    public RedundantIndexes redundantIndexes(String schema, String table) throws SQLException {
        IndexStats idx = indexStats(schema, table);
        // Group by (schema, table)
        Map<String, List<IndexStats.IndexStatsRow>> byTable = new TreeMap<>();
        for (IndexStats.IndexStatsRow r : idx.indexes()) {
            String key = r.schema() + "." + r.table();
            byTable.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }
        List<RedundantIndexes.Finding> findings = new ArrayList<>();
        for (List<IndexStats.IndexStatsRow> group : byTable.values()) {
            for (IndexStats.IndexStatsRow a : group) {
                List<String> aCols = a.columns();
                if (aCols.isEmpty()) continue;
                if (a.isUnique() || a.isPrimary()) continue;
                String aType = strLower(a.indexType());
                for (IndexStats.IndexStatsRow b : group) {
                    if (a == b) continue;
                    List<String> bCols = b.columns();
                    if (bCols.size() <= aCols.size()) continue;
                    if (!aType.equals(strLower(b.indexType()))) continue;
                    if (!bCols.subList(0, aCols.size()).equals(aCols)) continue;
                    findings.add(new RedundantIndexes.Finding(
                            a.schema(),
                            a.table(),
                            a.indexName(),
                            String.join(", ", aCols),
                            a.sizeBytes(),
                            b.indexName(),
                            String.join(", ", bCols),
                            a.indexType()));
                    break;
                }
            }
        }
        return new RedundantIndexes(resolveSchema(schema), table, findings.size(), findings);
    }

    // ---------------- fkIndexCoverage ----------------

    /**
     * Reports every foreign key on the child (FK-holding) side that does not have a supporting
     * index whose leading columns match the FK column list. This is a classic cause of slow
     * {@code DELETE}/{@code UPDATE} cascades and slow joins against the parent table.
     *
     * <p>Reads effective FKs through the dialect's live query when available, otherwise through
     * {@code DatabaseMetaData.getImportedKeys}; index information always comes from JDBC.
     * No structure snapshot is consulted. If {@code table} is null we scan every table in the schema.
     */
    public FkIndexCoverage fkIndexCoverage(String schema, String table) throws SQLException {
        String effectiveSchema = resolveSchema(schema);
        return executor.withConnection(conn -> {
            DatabaseMetaData md = conn.getMetaData();
            List<String> tables = table != null && !table.isBlank()
                    ? List.of(table)
                    : listUserTables(md, effectiveSchema);
            List<FkIndexCoverage.UncoveredEntry> uncovered = new ArrayList<>();
            int fkTotal = 0;
            for (String t : tables) {
                List<FkInfo> fks = fetchFks(conn, md, effectiveSchema, t);
                fkTotal += fks.size();
                if (fks.isEmpty()) continue;
                List<List<String>> indexPrefixes = fetchIndexPrefixes(md, effectiveSchema, t);
                for (FkInfo fk : fks) {
                    if (isCovered(fk.columns, indexPrefixes)) continue;
                    uncovered.add(new FkIndexCoverage.UncoveredEntry(
                            effectiveSchema, t, fk.name, fk.columns,
                            fk.referencedSchema, fk.referencedTable, fk.referencedColumns,
                            fk.columns));
                }
            }
            return new FkIndexCoverage(effectiveSchema, table, tables.size(), fkTotal,
                    uncovered.size(), uncovered);
        });
    }

    // ---------------- helpers ----------------

    private List<String> listUserTables(DatabaseMetaData md, String schema) throws SQLException {
        List<String> names = new ArrayList<>();
        try (ResultSet rs = md.getTables(null, schema, "%", new String[]{"TABLE", "PARTITIONED TABLE"})) {
            while (rs.next()) {
                names.add(rs.getString("TABLE_NAME"));
            }
        }
        return names;
    }

    private List<FkInfo> fetchFks(Connection conn, DatabaseMetaData md, String schema, String table)
            throws SQLException {
        String sql = dialect.tableForeignKeysQuery();
        if (sql != null) {
            List<FkInfo> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql,
                    ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                ps.setQueryTimeout(properties.queryTimeoutSeconds());
                ps.setFetchSize(properties.fetchSize() > 0 ? properties.fetchSize() : 100);
                ps.setString(1, schema == null ? "" : schema);
                ps.setString(2, table);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        FkInfo fk = new FkInfo(rs.getString("name"));
                        fk.referencedSchema = rs.getString("referenced_schema");
                        fk.referencedTable = rs.getString("referenced_table");
                        fk.columns.addAll(splitColumns(rs.getObject("columns")));
                        fk.referencedColumns.addAll(splitColumns(rs.getObject("referenced_columns")));
                        out.add(fk);
                    }
                }
            }
            return out;
        }
        Map<JdbcForeignKeyNames.Key, FkInfo> byName = new LinkedHashMap<>();
        JdbcForeignKeyNames names = new JdbcForeignKeyNames();
        try (ResultSet rs = md.getImportedKeys(null, schema, table)) {
            while (rs.next()) {
                JdbcForeignKeyNames.Key key = names.key(rs);
                FkInfo fk = byName.computeIfAbsent(key, k -> new FkInfo(k.name()));
                fk.referencedSchema = rs.getString("PKTABLE_SCHEM");
                fk.referencedTable  = rs.getString("PKTABLE_NAME");
                short seq = rs.getShort("KEY_SEQ");
                fk.columnsRaw.add(new OrderedCol(seq, rs.getString("FKCOLUMN_NAME")));
                fk.referencedColumnsRaw.add(new OrderedCol(seq, rs.getString("PKCOLUMN_NAME")));
            }
        }
        List<FkInfo> out = new ArrayList<>(byName.values());
        for (FkInfo fk : out) fk.sortColumns();
        return out;
    }

    private List<List<String>> fetchIndexPrefixes(DatabaseMetaData md, String schema, String table)
            throws SQLException {
        Map<String, List<OrderedCol>> byIndex = new LinkedHashMap<>();
        try (ResultSet rs = md.getIndexInfo(null, schema, table, false, false)) {
            while (rs.next()) {
                String idx = rs.getString("INDEX_NAME");
                String col = rs.getString("COLUMN_NAME");
                if (idx == null || col == null) continue;
                short pos = rs.getShort("ORDINAL_POSITION");
                byIndex.computeIfAbsent(idx, k -> new ArrayList<>()).add(new OrderedCol(pos, col));
            }
        }
        List<List<String>> prefixes = new ArrayList<>(byIndex.size());
        for (List<OrderedCol> cols : byIndex.values()) {
            cols.sort(Comparator.comparingInt(a -> a.pos));
            List<String> names = new ArrayList<>(cols.size());
            for (OrderedCol c : cols) names.add(c.name);
            prefixes.add(names);
        }
        return prefixes;
    }

    /** The FK is covered iff any index has an ordered column list starting with the FK columns. */
    private boolean isCovered(List<String> fkCols, List<List<String>> indexes) {
        List<String> fkLower = toLowerAll(fkCols);
        for (List<String> idx : indexes) {
            if (idx.size() < fkCols.size()) continue;
            List<String> prefix = toLowerAll(idx.subList(0, fkCols.size()));
            if (prefix.equals(fkLower)) return true;
        }
        return false;
    }

    private List<String> toLowerAll(List<String> src) {
        List<String> out = new ArrayList<>(src.size());
        for (String s : src) out.add(s == null ? null : s.toLowerCase(Locale.ROOT));
        return out;
    }

    private String resolveSchema(String schema) throws SQLException {
        return schemaResolver.resolve(schema);
    }

    /**
     * Case-insensitive lookup against a row map. Oracle reports column labels in upper case;
     * PostgreSQL preserves the alias case from the query (lower case here). This helper lets
     * engine-agnostic code access columns by their lower-case canonical name.
     */
    private static Object getCI(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v != null) return v;
        String upper = key.toUpperCase(Locale.ROOT);
        v = row.get(upper);
        if (v != null) return v;
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private static long toLong(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(v.toString().trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static boolean toBool(Object v) {
        switch (v) {
            case null -> {
                return false;
            }
            case Boolean b -> {
                return b;
            }
            case Number n -> {
                return n.longValue() != 0L;
            }
            default -> {
            }
        }
        String s = v.toString().trim();
        return "t".equalsIgnoreCase(s) || "true".equalsIgnoreCase(s)
                || "y".equalsIgnoreCase(s) || "yes".equalsIgnoreCase(s)
                || "1".equals(s);
    }

    private static String strLower(Object v) {
        return v == null ? "" : v.toString().toLowerCase(Locale.ROOT);
    }

    private static String strOrNull(Object v) {
        return v == null ? null : v.toString();
    }

    private static List<String> splitColumns(Object v) {
        if (v == null) return Collections.emptyList();
        String s = v.toString();
        if (s.isBlank()) return Collections.emptyList();
        String[] parts = s.split(",");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static Long toLongNull(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(v.toString().trim()); }
        catch (NumberFormatException e) { return null; }
    }

    private static Integer toIntNull(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try { return Integer.parseInt(v.toString().trim()); }
        catch (NumberFormatException e) { return null; }
    }

    private record OrderedCol(short pos, String name) {}

    private static final class FkInfo {
        final String name;
        String referencedSchema;
        String referencedTable;
        final List<OrderedCol> columnsRaw = new ArrayList<>();
        final List<OrderedCol> referencedColumnsRaw = new ArrayList<>();
        final List<String> columns = new ArrayList<>();
        final List<String> referencedColumns = new ArrayList<>();

        FkInfo(String name) { this.name = name; }

        void sortColumns() {
            columnsRaw.sort(Comparator.comparingInt(a -> a.pos));
            referencedColumnsRaw.sort(Comparator.comparingInt(a -> a.pos));
            for (OrderedCol c : columnsRaw) columns.add(c.name);
            for (OrderedCol c : referencedColumnsRaw) referencedColumns.add(c.name);
        }
    }
}
