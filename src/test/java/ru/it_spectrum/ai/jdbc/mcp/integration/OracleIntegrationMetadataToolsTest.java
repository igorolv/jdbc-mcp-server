package ru.it_spectrum.ai.jdbc.mcp.integration;

import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import ru.it_spectrum.ai.jdbc.mcp.model.metadata.Column;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@Tag("integration")
class OracleIntegrationMetadataToolsTest extends AbstractOracleToolsIntegrationTest {

    @Test
    void listsSchemasAndTables() {
        assertThat(textValues(array(metadataTools().listSchemas(connection(), false).schemas()))).contains(schema());

        ArrayNode tables = array(metadataTools().listTables(connection(), schema(), "%", null).tables());
        assertThat(findByField(tables, "name", "CUSTOMERS")).isNotNull();
        assertThat(findByField(tables, "name", "V_CUSTOMER_TOTALS")).isNotNull();
    }

    @Test
    void describesTableAndViewDefinition() {
        ObjectNode table = object(metadataTools().describeTable(connection(), schema(), "ORDERS"));
        assertThat(field(table, "name").asText()).isEqualTo("ORDERS");
        assertThat(findByField((ArrayNode) field(table, "columns"), "name", "CUSTOMER_ID")).isNotNull();
        assertThat(field(field(table, "primaryKey"), "name").asText()).isNotBlank();
        assertThat(findByField((ArrayNode) field(table, "checkConstraints"),
                "name", "ORDERS_TOTAL_NONNEGATIVE")).isNotNull();

        String viewDefinition = metadataTools().getViewDefinition(connection(), schema(), "V_CUSTOMER_TOTALS");
        assertThat(viewDefinition).containsIgnoringCase("FROM customers");

        ObjectNode events = object(metadataTools().describeTable(connection(), schema(), "EVENTS"));
        ObjectNode statusCheckValues = (ObjectNode) findByField(
                (ArrayNode) field(events, "checkConstraints"), "name", "EVENTS_STATUS_CHECK");
        assertThat(textValues((ArrayNode) field(statusCheckValues, "allowedValues")))
                .containsExactly("OK", "FAIL");
    }

    @Test
    void inheritsCommentsWhenSameNamedColumnsInViewDependenciesAgree() {
        var columns = metadataTools().describeTable(connection(), schema(), "V_ORDER_COMMENTS").columns();
        assertThat(columns).extracting(Column::name, Column::remarks)
                .containsExactly(
                        tuple("ID", null),
                        tuple("CUSTOMER_ID", "Customer identifier"),
                        tuple("NOTE", "Note attached to the order"),
                        tuple("BUYER_ID", null));

        var totals = metadataTools().describeTable(connection(), schema(), "V_CUSTOMER_TOTALS").columns();
        assertThat(totals).extracting(Column::name, Column::remarks)
                .contains(tuple("ID", null), tuple("NAME", "Customer name"));
    }

    @Test
    void exposesConstraintsAndTriggersViaDescribeTable() {
        ObjectNode orders = object(metadataTools().describeTable(connection(), schema(), "ORDERS"));
        ArrayNode checkConstraints = (ArrayNode) field(orders, "checkConstraints");
        ObjectNode check = (ObjectNode) findByField(checkConstraints, "name", "ORDERS_TOTAL_NONNEGATIVE");
        assertThat(check).isNotNull();
        assertThat(field(check, "definition").asText()).containsIgnoringCase("total");

        ObjectNode events = object(metadataTools().describeTable(connection(), schema(), "EVENTS"));
        ArrayNode eventChecks = (ArrayNode) field(events, "checkConstraints");
        ObjectNode statusCheck = (ObjectNode) findByField(eventChecks, "name", "EVENTS_STATUS_CHECK");
        assertThat(statusCheck).isNotNull();
        assertThat(textValues((ArrayNode) field(statusCheck, "columns")))
                .anySatisfy(c -> assertThat(c).isEqualToIgnoringCase("status"));
        assertThat(textValues((ArrayNode) field(statusCheck, "allowedValues")))
                .containsExactly("OK", "FAIL");

        ObjectNode customerNotes = object(metadataTools().describeTable(connection(), schema(), "CUSTOMER_NOTES"));
        ArrayNode triggers = (ArrayNode) field(customerNotes, "triggers");
        ObjectNode trigger = (ObjectNode) findByField(triggers, "name", "CUSTOMER_NOTES_TOUCH_TRG");
        assertThat(trigger).isNotNull();
        assertThat(field(trigger, "timing").asText()).isEqualTo("BEFORE");
        assertThat(textValues((ArrayNode) field(trigger, "events"))).contains("INSERT", "UPDATE");

        String definition = metadataTools().getTriggerDefinition(connection(),
                schema(), "CUSTOMER_NOTES", "CUSTOMER_NOTES_TOUCH_TRG");
        assertThat(definition).containsIgnoringCase("customer_notes_touch_trg");
    }

    @Test
    void listsRoutinesSequencesAndSearchResults() {
        ArrayNode routines = array(metadataTools().listRoutines(connection(), schema(), "CUSTOMER_COUNT%").routines());
        ObjectNode routine = (ObjectNode) findByField(routines, "name", "CUSTOMER_COUNT_FN");
        assertThat(routine).isNotNull();
        assertThat(field(routine, "type").asText()).isEqualTo("FUNCTION");

        String source = metadataTools().getRoutineDefinition(connection(), schema(), "CUSTOMER_COUNT_FN");
        assertThat(source).contains("COUNT(*)").contains("RETURN v_count");

        ArrayNode sequences = array(metadataTools().listSequences(connection(), schema()).sequences());
        assertThat(findByField(sequences, "name", "AUDIT_SEQ")).isNotNull();

        ArrayNode search = array(metadataTools().searchObjects(connection(), "CUSTOMER").objects());
        assertThat(findByField(search, "name", "CUSTOMERS")).isNotNull();
        assertThat(findByField(search, "name", "V_CUSTOMER_TOTALS")).isNotNull();
    }

    @Test
    void anUnknownTableIsNotFoundRatherThanAnEmptyDescription() {
        assertUnknownTableIsNotFound("ORDERS", "NO_SUCH_TABLE");
    }
}
