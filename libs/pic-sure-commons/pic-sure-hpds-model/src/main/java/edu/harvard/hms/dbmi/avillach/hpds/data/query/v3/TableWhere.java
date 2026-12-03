package edu.harvard.hms.dbmi.avillach.hpds.data.query.v3;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "Conditions on one table row. A patient matches when at least one of their rows matches.")
public record TableWhere(
    @Schema(
        description = "How `clauses` are combined. Defaults to AND.", requiredMode = Schema.RequiredMode.NOT_REQUIRED
    ) Operator operator, @Schema(description = "Conditions on the row's columns. No nesting.") List<TableClause> clauses
) {

    @Override
    public Operator operator() {
        return operator == null ? Operator.AND : operator;
    }

    @Override
    public List<TableClause> clauses() {
        return clauses == null ? List.of() : clauses;
    }
}
