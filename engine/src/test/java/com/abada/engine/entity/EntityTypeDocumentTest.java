package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.entity.EntityTypeDocument.Classification;
import com.abada.engine.entity.EntityTypeDocument.FieldRef;
import com.abada.engine.entity.EntityTypeDocument.FieldType;
import com.abada.engine.entity.EntityTypeDocument.InvalidEntityTypeException;
import com.abada.engine.entity.EntityTypeDocument.Literal;
import com.abada.engine.entity.EntityTypeDocument.Sequence;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** B1: the Entity Type document, its schema and the rules a schema cannot express. */
class EntityTypeDocumentTest {

    private static byte[] fixture() throws IOException {
        try (InputStream stream = EntityTypeDocumentTest.class.getClassLoader()
                .getResourceAsStream("entity/customer_kyc.entity.yaml")) {
            return stream.readAllBytes();
        }
    }

    private static byte[] yaml(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String minimal(String businessKey, String fields) {
        return """
                version: abada.io/v1
                kind: EntityType
                metadata: { key: case_file, name: Case file }
                business_key: %s
                fields:
                %s
                """.formatted(businessKey, fields);
    }

    private static InvalidEntityTypeException rejected(String text) {
        try {
            EntityTypeDocument.parse(yaml(text));
        } catch (InvalidEntityTypeException exception) {
            return exception;
        }
        throw new AssertionError("expected the document to be rejected:\n" + text);
    }

    @Test
    void parsesTheCustomerKycSketchOfTheTaskSpecs() throws IOException {
        EntityTypeDocument type = EntityTypeDocument.parse(fixture());

        assertThat(type.key()).isEqualTo("customer_kyc");
        assertThat(type.name()).isEqualTo("Customer KYC file");
        assertThat(type.owner()).isEqualTo("compliance");
        assertThat(type.fields()).extracting(EntityTypeDocument.Field::name).containsExactly(
                "full_name", "address", "country", "risk_level", "status", "id_document", "owners");
        assertThat(type.field("full_name").classification()).isEqualTo(Classification.PII);
        assertThat(type.field("full_name").required()).isTrue();
        assertThat(type.field("country").classification()).isEqualTo(Classification.PUBLIC);
        assertThat(type.field("risk_level").enumValues()).containsExactly("low", "medium", "high");
        assertThat(type.field("address").fields()).extracting(EntityTypeDocument.Field::name)
                .containsExactly("street", "city");
        assertThat(type.field("owners").items().type()).isEqualTo(FieldType.STRING);
        assertThat(type.businessKey().parts()).containsExactly(
                new Literal("KYC-"), new FieldRef("country"), new Literal("-"), new Sequence(6));
        assertThat(type.change().defaults()).isEqualTo(new EntityTypeDocument.Approvals(1, true));
        assertThat(type.change().sensitiveFieldsNeed()).isEqualTo(2);
        assertThat(type.change().processes()).extracting(EntityTypeDocument.ChangeProcess::key)
                .containsExactly("kyc_address_change", "kyc_risk_review", "kyc_closure");
        assertThat(type.change().processes().get(1).approvals().min()).isEqualTo(2);
        assertThat(type.change().processes().get(2).approvals()).isEqualTo(type.change().defaults());
        assertThat(type.retention()).isEqualTo(new EntityTypeDocument.Retention(10, true));
    }

    @Test
    void appliesSafeDefaultsWhenChangeIsOmitted() {
        EntityTypeDocument type = EntityTypeDocument.parse(yaml(minimal("{ from_start_input: case_ref }",
                "  - { name: title, type: string }")));

        assertThat(type.businessKey().fromStartInput()).isEqualTo("case_ref");
        assertThat(type.change().defaults()).isEqualTo(new EntityTypeDocument.Approvals(1, true));
        assertThat(type.change().sensitiveFieldsNeed()).isEqualTo(2);
        assertThat(type.change().processes()).isEmpty();
        assertThat(type.retention()).isNull();
    }

    @Test
    void schemaViolationsCarryTheirPointer() {
        InvalidEntityTypeException exception = rejected("""
                version: abada.io/v1
                kind: EntityType
                metadata: { key: Bad Key, name: x }
                business_key: { template: "A-${seq:4}" }
                fields:
                  - { name: title, type: text }
                """);

        assertThat(exception.schemaViolation()).isTrue();
        assertThat(exception.issues()).extracting(EntityTypeDocument.Issue::path)
                .contains("/metadata/key", "/fields/0/type");
    }

    @Test
    void rejectsUnknownKeysAndApprovalsBelowOne() {
        assertThat(rejected(minimal("{ template: \"A-${seq:4}\" }", "  - { name: title, type: string }")
                + "surprise: true\n").schemaViolation()).isTrue();
        InvalidEntityTypeException noApprover = rejected(minimal("{ template: \"A-${seq:4}\" }",
                "  - { name: title, type: string }") + "change: { defaults: { approvals: { min: 0 } } }\n");
        assertThat(noApprover.issues()).extracting(EntityTypeDocument.Issue::path)
                .contains("/change/defaults/approvals/min");
    }

    @Test
    void businessKeyNeedsExactlyOneSource() {
        assertThat(rejected(minimal("{ template: \"A-${seq:4}\", from_start_input: ref }",
                "  - { name: title, type: string }")).schemaViolation()).isTrue();
        assertThat(rejected(minimal("{}", "  - { name: title, type: string }")).schemaViolation()).isTrue();
    }

    @Test
    void businessKeyTemplateRules() {
        String fields = """
                  - { name: country, type: string, required: true }
                  - { name: city, type: string }
                  - { name: holder, type: string, required: true, classification: pii }
                  - { name: tags, type: list, required: true, items: { type: string } }
                """;
        assertThat(rejected(minimal("{ template: \"KYC-${nope}\" }", fields)).issues())
                .anyMatch(issue -> issue.message().contains("names no declared field"));
        assertThat(rejected(minimal("{ template: \"KYC-${city}\" }", fields)).issues())
                .anyMatch(issue -> issue.message().contains("must be a required field"));
        assertThat(rejected(minimal("{ template: \"KYC-${holder}\" }", fields)).issues())
                .anyMatch(issue -> issue.message().contains("pii field"));
        assertThat(rejected(minimal("{ template: \"KYC-${tags}\" }", fields)).issues())
                .anyMatch(issue -> issue.message().contains("is a list field"));
        assertThat(rejected(minimal("{ template: \"KYC\" }", fields)).issues())
                .anyMatch(issue -> issue.message().contains("at least one"));
        assertThat(rejected(minimal("{ template: \"A-${seq:3}-${seq:4}\" }", fields)).issues())
                .anyMatch(issue -> issue.message().contains("once"));
        assertThat(rejected(minimal("{ template: \"A-${seq:0}\" }", fields)).issues())
                .anyMatch(issue -> issue.message().contains("1 to 12 digits"));
        assertThat(rejected(minimal("{ template: \"A B-${seq:4}\" }", fields)).issues())
                .anyMatch(issue -> issue.message().contains("may only use letters"));
        InvalidEntityTypeException semantic = rejected(minimal("{ template: \"KYC-${nope}\" }", fields));
        assertThat(semantic.schemaViolation()).isFalse();
        assertThat(semantic.issues()).allMatch(issue -> issue.path().equals("/business_key/template"));
    }

    @Test
    void fieldRules() {
        String key = "{ template: \"A-${seq:4}\" }";
        assertThat(rejected(minimal(key, """
                  - { name: title, type: string }
                  - { name: title, type: number }
                """)).issues()).anyMatch(issue -> issue.path().equals("/fields/1/name"));
        assertThat(rejected(minimal(key, "  - { name: level, type: enum }")).issues())
                .anyMatch(issue -> issue.message().contains("must list its values"));
        assertThat(rejected(minimal(key, "  - { name: level, type: number, enum: [a] }")).issues())
                .anyMatch(issue -> issue.path().equals("/fields/0/enum"));
        assertThat(rejected(minimal(key, "  - { name: level, type: enum, enum: [a, a] }")).issues())
                .anyMatch(issue -> issue.path().equals("/fields/0/enum/1"));
        assertThat(rejected(minimal(key, "  - { name: items, type: list }")).issues())
                .anyMatch(issue -> issue.message().contains("must declare items"));
        assertThat(rejected(minimal(key, "  - { name: grid, type: list, items: { type: list } }")).issues())
                .anyMatch(issue -> issue.path().equals("/fields/0/items/type"));
        assertThat(rejected(minimal(key, "  - { name: amount, type: number, pattern: \"x\" }")).issues())
                .anyMatch(issue -> issue.path().equals("/fields/0/pattern"));
        assertThat(rejected(minimal(key, "  - { name: code, type: string, pattern: \"[\" }")).issues())
                .anyMatch(issue -> issue.message().contains("regular expression"));
        assertThat(rejected(minimal(key, "  - { name: amount, type: number, minimum: 5, maximum: 1 }")).issues())
                .anyMatch(issue -> issue.path().equals("/fields/0/minimum"));
        assertThat(rejected(minimal(key, "  - { name: title, type: string, fields: [{ name: a, type: string }] }"))
                .issues()).anyMatch(issue -> issue.path().equals("/fields/0/fields"));
        assertThat(rejected(minimal(key, """
                  - name: address
                    type: object
                    fields:
                      - { name: city, type: string }
                      - { name: city, type: string }
                """)).issues()).anyMatch(issue -> issue.path().equals("/fields/0/fields/1/name"));
    }

    @Test
    void changeProcessRules() {
        String head = minimal("{ template: \"A-${seq:4}\" }", """
                  - { name: status, type: string }
                  - { name: risk, type: string, classification: sensitive }
                """);
        assertThat(rejected(head + """
                change:
                  processes:
                    - { key: closure, fields: [status, owner] }
                """).issues()).anyMatch(issue -> issue.path().equals("/change/processes/0/fields/1")
                        && issue.message().contains("does not declare"));
        assertThat(rejected(head + """
                change:
                  processes:
                    - { key: closure, fields: [status] }
                    - { key: closure, fields: [risk] }
                """).issues()).anyMatch(issue -> issue.path().equals("/change/processes/1/key"));
        assertThat(rejected(head + """
                change:
                  processes:
                    - { key: closure, fields: [status, status] }
                """).issues()).anyMatch(issue -> issue.message().contains("repeated"));
        assertThat(rejected(head + """
                change:
                  processes:
                    - { key: closure, fields: [] }
                """).schemaViolation()).isTrue();
        assertThat(rejected(head + """
                change:
                  defaults: { approvals: { min: 3 }, sensitive_fields_need: 2 }
                """).issues()).anyMatch(issue -> issue.path().equals("/change/defaults/sensitive_fields_need"));
    }

    @Test
    void rejectsEmptyOversizedAndNonYamlDocuments() {
        assertThatThrownBy(() -> EntityTypeDocument.parse(new byte[0]))
                .isInstanceOf(InvalidEntityTypeException.class).hasMessageContaining("empty");
        assertThatThrownBy(() -> EntityTypeDocument.parse(new byte[EntityTypeDocument.MAX_BYTES + 1]))
                .isInstanceOf(InvalidEntityTypeException.class).hasMessageContaining("KiB");
        assertThatThrownBy(() -> EntityTypeDocument.parse(yaml("fields: [unclosed")))
                .isInstanceOf(InvalidEntityTypeException.class).hasMessageContaining("not valid YAML");
        assertThatThrownBy(() -> EntityTypeDocument.parse(yaml("- a\n- b\n")))
                .isInstanceOf(InvalidEntityTypeException.class).hasMessageContaining("mapping");
    }
}
