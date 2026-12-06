package com.abada.engine.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.core.model.EntityBindingMeta;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** B2: {@code metadata.entity} in APL. Checks against the Entity Type itself happen at deployment. */
class AplEntityBindingParserTest {
    private final AplParser parser = new AplParser();

    @Test
    void compilesACreateBindingWithItsMapping() {
        var result = parser.parseDetailed(document("""
                  entity:
                    type: customer_kyc
                    mapping:
                      full_name: ${applicant.name}
                      country: ${applicant.country}
                """));
        EntityBindingMeta binding = result.definition().getEntityBinding();
        assertThat(binding.typeKey()).isEqualTo("customer_kyc");
        assertThat(binding.mode()).isEqualTo(EntityBindingMeta.Mode.CREATE);
        assertThat(binding.sealOn()).isEqualTo(EntityBindingMeta.SealOn.END);
        assertThat(binding.mapping()).containsExactly(Map.entry("full_name", "${applicant.name}"),
                Map.entry("country", "${applicant.country}"));
        assertThat(result.report().issues()).isEmpty();
    }

    @Test
    void aProcessWithoutEntityHasNoBinding() {
        assertThat(parser.parse(document("")).getEntityBinding()).isNull();
    }

    @Test
    void refusesModesNotAvailableYetAndBadMappings() {
        assertThatThrownBy(() -> parser.parse(document("""
                  entity:
                    type: customer_kyc
                    mode: read
                    seal_on: start
                    mapping:
                      Full-Name: ${a}
                      country: ${a +}
                """))).isInstanceOf(BpmnValidationException.class)
                .satisfies(error -> assertThat(((BpmnValidationException) error).getIssues())
                        .extracting(issue -> issue.path())
                        .contains("/metadata/entity/mode", "/metadata/entity/seal_on",
                                "/metadata/entity/mapping/Full-Name", "/metadata/entity/mapping/country"));
        assertThatThrownBy(() -> parser.parse(document("""
                  entity:
                    type: customer_kyc
                    mapping: {}
                """))).isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("at least one entity field");
    }

    private static byte[] document(String entity) {
        return ("""
                version: abada.io/v1
                metadata:
                  key: kyc_onboarding
                  name: KYC onboarding
                """ + entity + """
                flow:
                  entry: start
                  nodes:
                    - id: start
                      type: webhook
                      next: done
                    - id: done
                      type: end
                """).getBytes(StandardCharsets.UTF_8);
    }
}
