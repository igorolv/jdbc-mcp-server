package ru.it_spectrum.ai.jdbc.mcp.dialect;

import org.postgresql.PGResultSetMetaData;
import ru.it_spectrum.ai.jdbc.mcp.model.metadata.Column;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Inherits missing PostgreSQL view and materialized-view column comments from their direct base
 * columns as reported by PgJDBC's {@link PGResultSetMetaData} on the prepared view definition.
 *
 * <p>Decompiles view definitions with {@code pg_get_viewdef(c.oid, true)} and prepares them on the
 * same connection without executing them. Batches multiple view definitions into a single
 * {@code CROSS JOIN} query bounded by output column count (below PostgreSQL's 1,664 target-list
 * limit) and SQL text length, falling back to individual view preparation if a batch fails.
 */
final class PostgresViewColumnCommentInheritor {

    /**
     * Maximum output columns across a single {@code CROSS JOIN} describe batch. Kept comfortably
     * below PostgreSQL's hard target-list limit of 1,664 columns.
     */
    static final int DEFAULT_MAX_BATCH_COLUMNS = 1_200;

    /** Maximum SQL character length of a single {@code CROSS JOIN} describe batch. */
    static final int DEFAULT_MAX_BATCH_SQL_CHARS = 131_072;

    /** Maximum relation lookup batch size (two bind parameters per relation). */
    static final int RELATION_LOOKUP_BATCH_SIZE = 500;

    /** Maximum view dependency chain depth when resolving nested views. */
    static final int MAX_VIEW_DEPTH = 8;

    private final int maxBatchColumns;
    private final int maxBatchSqlChars;
    private final int maxViewDepth;

    PostgresViewColumnCommentInheritor() {
        this(DEFAULT_MAX_BATCH_COLUMNS, DEFAULT_MAX_BATCH_SQL_CHARS, MAX_VIEW_DEPTH);
    }

    PostgresViewColumnCommentInheritor(int maxBatchColumns, int maxBatchSqlChars, int maxViewDepth) {
        this.maxBatchColumns = Math.max(1, maxBatchColumns);
        this.maxBatchSqlChars = Math.max(1, maxBatchSqlChars);
        this.maxViewDepth = Math.max(1, maxViewDepth);
    }

    record RelationRef(String schema, String name) {}

    record ColumnRef(String schema, String table, String column) {
        RelationRef relation() {
            return new RelationRef(schema, table);
        }
    }

    private record ViewTarget(RelationRef relation, String definition, List<String> columnNames) {}

    private record RelationMetadata(
            RelationRef relation,
            char relkind,
            String viewDefinition,
            List<String> columnNames,
            Map<String, String> commentsByColumn
    ) {
        boolean isViewOrMatView() {
            return relkind == 'v' || relkind == 'm';
        }
    }

    Map<String, List<Column>> enrich(Connection connection, String schema,
                                     Map<String, List<Column>> columnsByTable,
                                     int queryTimeoutSeconds, int fetchSize) throws SQLException {
        if (columnsByTable == null || columnsByTable.isEmpty()) {
            return columnsByTable;
        }
        String effectiveSchema = schema == null ? "" : schema;
        Set<RelationRef> initialViewsToCheck = new LinkedHashSet<>();
        for (Map.Entry<String, List<Column>> entry : columnsByTable.entrySet()) {
            List<Column> cols = entry.getValue();
            if (cols == null || cols.isEmpty()) continue;
            if (hasMissingComment(cols)) {
                initialViewsToCheck.add(new RelationRef(effectiveSchema, entry.getKey()));
            }
        }
        if (initialViewsToCheck.isEmpty()) {
            return columnsByTable;
        }

        Map<RelationRef, RelationMetadata> metadataCache = new LinkedHashMap<>();
        Map<RelationRef, Map<String, ColumnRef>> viewLineageCache = new LinkedHashMap<>();

        try {
            loadRelationMetadata(connection, initialViewsToCheck, metadataCache, queryTimeoutSeconds, fetchSize);
        } catch (SQLException ignored) {
            return columnsByTable;
        }

        List<ViewTarget> initialViewTargets = new ArrayList<>();
        for (RelationRef ref : initialViewsToCheck) {
            RelationMetadata meta = metadataCache.get(ref);
            if (meta != null && meta.isViewOrMatView() && hasUsableDefinition(meta.viewDefinition())) {
                List<Column> jdbcCols = columnsByTable.get(ref.name());
                List<String> colNames = jdbcCols != null && !jdbcCols.isEmpty()
                        ? jdbcCols.stream().map(Column::name).toList()
                        : meta.columnNames();
                if (!colNames.isEmpty()) {
                    initialViewTargets.add(new ViewTarget(ref, meta.viewDefinition(), colNames));
                }
            }
        }
        if (initialViewTargets.isEmpty()) {
            return columnsByTable;
        }

        describeViewsInBatches(connection, initialViewTargets, viewLineageCache, queryTimeoutSeconds);

        Set<ColumnRef> frontier = new LinkedHashSet<>();
        for (ViewTarget target : initialViewTargets) {
            Map<String, ColumnRef> lineage = viewLineageCache.get(target.relation());
            if (lineage == null || lineage.isEmpty()) continue;
            List<Column> cols = columnsByTable.get(target.relation().name());
            if (cols == null) continue;
            for (Column col : cols) {
                if (isBlank(col.remarks())) {
                    ColumnRef base = lineage.get(col.name());
                    if (base != null && !base.relation().equals(target.relation())) {
                        frontier.add(base);
                    }
                }
            }
        }

        for (int depth = 0; depth < maxViewDepth && !frontier.isEmpty(); depth++) {
            Set<RelationRef> unknownRelations = new LinkedHashSet<>();
            for (ColumnRef colRef : frontier) {
                if (!metadataCache.containsKey(colRef.relation())) {
                    unknownRelations.add(colRef.relation());
                }
            }
            if (!unknownRelations.isEmpty()) {
                try {
                    loadRelationMetadata(connection, unknownRelations, metadataCache, queryTimeoutSeconds, fetchSize);
                } catch (SQLException ignored) {
                    break;
                }
            }

            List<ViewTarget> nextViewsToDescribe = new ArrayList<>();
            Set<RelationRef> queuedViews = new LinkedHashSet<>();
            for (ColumnRef colRef : frontier) {
                RelationMetadata meta = metadataCache.get(colRef.relation());
                if (meta == null) continue;
                String ownComment = meta.commentsByColumn().get(colRef.column());
                if (!isBlank(ownComment)) {
                    continue;
                }
                if (meta.isViewOrMatView()
                        && hasUsableDefinition(meta.viewDefinition())
                        && !meta.columnNames().isEmpty()
                        && !viewLineageCache.containsKey(meta.relation())
                        && queuedViews.add(meta.relation())) {
                    nextViewsToDescribe.add(new ViewTarget(
                            meta.relation(), meta.viewDefinition(), meta.columnNames()));
                }
            }

            if (nextViewsToDescribe.isEmpty()) {
                break;
            }
            describeViewsInBatches(connection, nextViewsToDescribe, viewLineageCache, queryTimeoutSeconds);

            Set<ColumnRef> nextFrontier = new LinkedHashSet<>();
            for (ColumnRef colRef : frontier) {
                RelationMetadata meta = metadataCache.get(colRef.relation());
                if (meta == null || !isBlank(meta.commentsByColumn().get(colRef.column()))) {
                    continue;
                }
                Map<String, ColumnRef> lineage = viewLineageCache.get(colRef.relation());
                if (lineage == null) continue;
                ColumnRef nextBase = lineage.get(colRef.column());
                if (nextBase != null && !nextBase.equals(colRef)) {
                    nextFrontier.add(nextBase);
                }
            }
            frontier = nextFrontier;
        }

        Map<String, List<Column>> enriched = new LinkedHashMap<>(columnsByTable.size());
        for (Map.Entry<String, List<Column>> entry : columnsByTable.entrySet()) {
            String tableName = entry.getKey();
            List<Column> cols = entry.getValue();
            RelationRef viewRef = new RelationRef(effectiveSchema, tableName);
            Map<String, ColumnRef> lineage = viewLineageCache.get(viewRef);
            if (cols == null || cols.isEmpty() || lineage == null || lineage.isEmpty()) {
                enriched.put(tableName, cols);
                continue;
            }
            List<Column> updatedCols = new ArrayList<>(cols.size());
            boolean changed = false;
            for (Column col : cols) {
                if (!isBlank(col.remarks())) {
                    updatedCols.add(col);
                    continue;
                }
                String inherited = resolveInheritedComment(
                        new ColumnRef(effectiveSchema, tableName, col.name()),
                        lineage.get(col.name()),
                        metadataCache,
                        viewLineageCache);
                if (!isBlank(inherited)) {
                    updatedCols.add(new Column(
                            col.name(),
                            col.ordinalPosition(),
                            col.typeName(),
                            col.size(),
                            col.decimalDigits(),
                            col.nullable(),
                            col.defaultValue(),
                            inherited,
                            col.autoIncrement()));
                    changed = true;
                } else {
                    updatedCols.add(col);
                }
            }
            enriched.put(tableName, changed ? List.copyOf(updatedCols) : cols);
        }
        return enriched;
    }

    private String resolveInheritedComment(ColumnRef origin,
                                           ColumnRef firstTarget,
                                           Map<RelationRef, RelationMetadata> metadataCache,
                                           Map<RelationRef, Map<String, ColumnRef>> viewLineageCache) {
        if (firstTarget == null) return null;
        Set<ColumnRef> visited = new LinkedHashSet<>();
        visited.add(origin);
        ColumnRef current = firstTarget;
        for (int depth = 0; depth < maxViewDepth && current != null; depth++) {
            if (!visited.add(current)) {
                return null;
            }
            RelationMetadata meta = metadataCache.get(current.relation());
            if (meta == null) {
                return null;
            }
            String comment = meta.commentsByColumn().get(current.column());
            if (!isBlank(comment)) {
                return comment;
            }
            if (!meta.isViewOrMatView()) {
                return null;
            }
            Map<String, ColumnRef> lineage = viewLineageCache.get(current.relation());
            if (lineage == null) {
                return null;
            }
            current = lineage.get(current.column());
        }
        return null;
    }

    private void loadRelationMetadata(Connection connection,
                                      Collection<RelationRef> relations,
                                      Map<RelationRef, RelationMetadata> metadataCache,
                                      int queryTimeoutSeconds,
                                      int fetchSize) throws SQLException {
        List<RelationRef> toLoad = relations.stream()
                .filter(r -> r.schema() != null && !r.schema().isBlank()
                        && r.name() != null && !r.name().isBlank()
                        && !metadataCache.containsKey(r))
                .distinct()
                .toList();
        if (toLoad.isEmpty()) return;

        for (int start = 0; start < toLoad.size(); start += RELATION_LOOKUP_BATCH_SIZE) {
            List<RelationRef> batch = toLoad.subList(start, Math.min(start + RELATION_LOOKUP_BATCH_SIZE, toLoad.size()));
            String sql = relationMetadataQuery(batch.size());
            Map<RelationRef, Character> kinds = new LinkedHashMap<>();
            Map<RelationRef, String> defs = new LinkedHashMap<>();
            Map<RelationRef, List<String>> columns = new LinkedHashMap<>();
            Map<RelationRef, Map<String, String>> comments = new LinkedHashMap<>();

            try (PreparedStatement ps = connection.prepareStatement(sql,
                    ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                if (queryTimeoutSeconds > 0) {
                    ps.setQueryTimeout(queryTimeoutSeconds);
                }
                ps.setFetchSize(fetchSize > 0 ? fetchSize : 100);
                int bindIndex = 1;
                for (RelationRef ref : batch) {
                    ps.setString(bindIndex++, ref.schema());
                    ps.setString(bindIndex++, ref.name());
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String relSchema = rs.getString("schema");
                        String relName = rs.getString("table_name");
                        String kindStr = rs.getString("relkind");
                        String viewDef = rs.getString("view_def");
                        String colName = rs.getString("column_name");
                        String comment = rs.getString("comment");
                        if (relSchema == null || relName == null) continue;
                        RelationRef ref = new RelationRef(relSchema, relName);
                        kinds.putIfAbsent(ref, kindStr != null && !kindStr.isEmpty() ? kindStr.charAt(0) : 'r');
                        if (viewDef != null) {
                            defs.putIfAbsent(ref, viewDef);
                        }
                        if (colName != null) {
                            columns.computeIfAbsent(ref, ignored -> new ArrayList<>()).add(colName);
                            if (!isBlank(comment)) {
                                comments.computeIfAbsent(ref, ignored -> new LinkedHashMap<>())
                                        .put(colName, comment);
                            }
                        }
                    }
                }
            }

            for (RelationRef ref : batch) {
                Character kind = kinds.get(ref);
                if (kind == null) {
                    metadataCache.put(ref, null);
                } else {
                    metadataCache.put(ref, new RelationMetadata(
                            ref,
                            kind,
                            defs.get(ref),
                            List.copyOf(columns.getOrDefault(ref, List.of())),
                            Map.copyOf(comments.getOrDefault(ref, Map.of()))));
                }
            }
        }
    }

    static String relationMetadataQuery(int relationCount) {
        String placeholders = String.join(", ", Collections.nCopies(relationCount, "(?, ?)"));
        return """
                SELECT n.nspname AS schema,
                       c.relname AS table_name,
                       c.relkind::text AS relkind,
                       CASE WHEN c.relkind IN ('v', 'm') THEN pg_get_viewdef(c.oid, true) END AS view_def,
                       a.attname::text AS column_name,
                       a.attnum AS ordinal_position,
                       col_description(c.oid, a.attnum) AS comment
                FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                LEFT JOIN pg_attribute a
                  ON a.attrelid = c.oid
                 AND a.attnum > 0
                 AND NOT a.attisdropped
                WHERE (n.nspname, c.relname) IN (%s)
                ORDER BY n.nspname, c.relname, a.attnum
                """.formatted(placeholders);
    }

    private void describeViewsInBatches(Connection connection,
                                        List<ViewTarget> targets,
                                        Map<RelationRef, Map<String, ColumnRef>> viewLineageCache,
                                        int queryTimeoutSeconds) {
        for (List<ViewTarget> batch : partitionViewBatches(targets)) {
            if (!tryDescribeBatch(connection, batch, viewLineageCache, queryTimeoutSeconds) && batch.size() > 1) {
                for (ViewTarget single : batch) {
                    tryDescribeBatch(connection, List.of(single), viewLineageCache, queryTimeoutSeconds);
                }
            }
        }
    }

    List<List<ViewTarget>> partitionViewBatches(List<ViewTarget> targets) {
        List<List<ViewTarget>> batches = new ArrayList<>();
        List<ViewTarget> current = new ArrayList<>();
        int currentColumns = 0;
        int currentSqlChars = 0;

        for (ViewTarget target : targets) {
            int cols = target.columnNames().size();
            String cleanedDef = stripTrailingSemicolons(target.definition());
            if (cols <= 0 || cleanedDef.isEmpty()) continue;
            int estimatedFragmentChars = cleanedDef.length() + 48;

            if (!current.isEmpty()
                    && (currentColumns + cols > maxBatchColumns
                    || currentSqlChars + estimatedFragmentChars > maxBatchSqlChars)) {
                batches.add(List.copyOf(current));
                current.clear();
                currentColumns = 0;
                currentSqlChars = 0;
            }
            current.add(new ViewTarget(target.relation(), cleanedDef, target.columnNames()));
            currentColumns += cols;
            currentSqlChars += estimatedFragmentChars;
        }
        if (!current.isEmpty()) {
            batches.add(List.copyOf(current));
        }
        return batches;
    }

    private boolean tryDescribeBatch(Connection connection,
                                     List<ViewTarget> batch,
                                     Map<RelationRef, Map<String, ColumnRef>> viewLineageCache,
                                     int queryTimeoutSeconds) {
        if (batch.isEmpty()) return true;
        String sql = buildBatchDescribeSql(batch);
        int expectedTotalColumns = batch.stream().mapToInt(v -> v.columnNames().size()).sum();

        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            if (queryTimeoutSeconds > 0) {
                ps.setQueryTimeout(queryTimeoutSeconds);
            }
            ResultSetMetaData rsmd = ps.getMetaData();
            if (rsmd == null || rsmd.getColumnCount() != expectedTotalColumns) {
                return false;
            }
            if (!rsmd.isWrapperFor(PGResultSetMetaData.class)) {
                return false;
            }
            PGResultSetMetaData pgMeta = rsmd.unwrap(PGResultSetMetaData.class);
            int rsColIndex = 1;
            for (ViewTarget view : batch) {
                Map<String, ColumnRef> colMap = new LinkedHashMap<>();
                for (String viewColName : view.columnNames()) {
                    String baseSchema = pgMeta.getBaseSchemaName(rsColIndex);
                    String baseTable = pgMeta.getBaseTableName(rsColIndex);
                    String baseCol = pgMeta.getBaseColumnName(rsColIndex);
                    rsColIndex++;
                    if (!isBlank(baseSchema) && !isBlank(baseTable) && !isBlank(baseCol)) {
                        colMap.put(viewColName, new ColumnRef(baseSchema, baseTable, baseCol));
                    }
                }
                viewLineageCache.put(view.relation(), Map.copyOf(colMap));
            }
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    static String buildBatchDescribeSql(List<ViewTarget> batch) {
        if (batch.size() == 1) {
            return stripTrailingSemicolons(batch.getFirst().definition());
        }
        StringJoiner selectItems = new StringJoiner(", ");
        StringJoiner fromItems = new StringJoiner("\nCROSS JOIN ");
        for (int i = 0; i < batch.size(); i++) {
            String alias = "__mcp_v" + i;
            selectItems.add(alias + ".*");
            fromItems.add("(\n" + stripTrailingSemicolons(batch.get(i).definition()) + "\n) " + alias);
        }
        return "SELECT " + selectItems + "\nFROM " + fromItems;
    }

    static String stripTrailingSemicolons(String sql) {
        if (sql == null) return "";
        String trimmed = sql.trim();
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private static boolean hasMissingComment(List<Column> cols) {
        for (Column col : cols) {
            if (col != null && isBlank(col.remarks())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasUsableDefinition(String definition) {
        return !stripTrailingSemicolons(definition).isEmpty();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
