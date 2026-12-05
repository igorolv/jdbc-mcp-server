package ru.it_spectrum.ai.jdbc.mcp.model.metadata;

import io.swagger.v3.oas.annotations.media.Schema;
import ru.it_spectrum.ai.jdbc.mcp.model.Opaque;
import java.util.List;

@Schema(description = "Full table or view description in one payload: columns, keys, indexes, constraints, allowed values, references, and triggers.")
public record TableDescription(
        @Schema(nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String schema,
        @Schema(nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String name,
        @Schema(description = "Described object type, such as TABLE, VIEW, or MATERIALIZED VIEW.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String type,
        @Schema(description = "Database comment or description attached to the object, when the driver exposes it.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String remarks,
        @Schema(description = "Column list in database order; for keys, indexes, and joins the order is significant.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        List<Column> columns,
        @Schema(description = "Primary key metadata for the table, null when no primary key is declared or visible.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        PrimaryKey primaryKey,
        @Schema(description = "Unique constraints declared on the table.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        List<UniqueConstraint> uniqueConstraints,
        @Schema(description = "Indexes available on the table or returned by an index-statistics scan.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        List<Index> indexes,
        @Schema(description = "Effective outgoing foreign keys of the described table.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        List<ForeignKey> foreignKeys,
        @Schema(description = "Incoming foreign keys from other tables that reference this table (opaque).", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        List<Opaque<IncomingForeignKey>> referencedBy,
        @Schema(description = "CHECK constraints declared on the table, with raw expression and parsed allowed values when available.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        List<CheckConstraint> checkConstraints,
        @Schema(description = "Triggers attached to the table, usually without full body unless requested (opaque).", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        List<Opaque<Trigger>> triggers
) {
}
