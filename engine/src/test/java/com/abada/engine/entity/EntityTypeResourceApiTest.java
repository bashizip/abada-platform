package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

/**
 * B1 through the API: ENTITY_TYPE resources are validated on every save,
 * their key is unique per project, and {@code POST /v1/apl/validate} checks an
 * Entity Type without saving while APL validation is unchanged.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class EntityTypeResourceApiTest {
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};

    @Autowired private TestRestTemplate rest;
    @Autowired private DatabaseTestHelper databaseTestHelper;

    private HttpHeaders alice;
    private String projectId;
    private String resourcesFolderId;
    private String kyc;

    @BeforeEach
    void setUp() throws IOException {
        databaseTestHelper.cleanup();
        alice = new HttpHeaders();
        alice.set("X-User", "alice");
        alice.set("X-Groups", "abada-task-user");
        ResponseEntity<Map<String, Object>> created = rest.exchange("/v1/projects", HttpMethod.POST,
                new HttpEntity<>(Map.of("slug", "kyc-demo", "name", "KYC Demo", "description", ""), alice), MAP);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        projectId = (String) created.getBody().get("id");
        ResponseEntity<List<Map<String, Object>>> tree = rest.exchange("/v1/projects/" + projectId + "/tree",
                HttpMethod.GET, new HttpEntity<>(alice), new ParameterizedTypeReference<>() {});
        resourcesFolderId = tree.getBody().stream()
                .filter(node -> "FOLDER".equals(node.get("kind")) && "resources".equals(node.get("name")))
                .map(node -> (String) node.get("id")).findFirst().orElseThrow();
        try (InputStream stream = getClass().getClassLoader().getResourceAsStream("entity/customer_kyc.entity.yaml")) {
            kyc = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String b64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private ResponseEntity<Map<String, Object>> create(String name, String kind, String content) {
        return rest.exchange("/v1/projects/" + projectId + "/resources", HttpMethod.POST,
                new HttpEntity<>(Map.of("name", name, "folderId", resourcesFolderId, "kind", kind,
                        "contentType", "application/yaml", "contentBase64", b64(content)), alice), MAP);
    }

    private ResponseEntity<Map<String, Object>> validate(String source, String project, String resourceId) {
        Map<String, Object> body = new HashMap<>();
        body.put("source", source);
        if (project != null) body.put("projectId", project);
        if (resourceId != null) body.put("resourceId", resourceId);
        return rest.exchange("/v1/apl/validate", HttpMethod.POST, new HttpEntity<>(body, alice), MAP);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> issues(ResponseEntity<Map<String, Object>> response) {
        Object issues = response.getBody().get("issues");
        if (issues == null) {
            issues = ((Map<String, Object>) response.getBody().get("details")).get("issues");
        }
        return (List<Map<String, Object>>) issues;
    }

    @Test
    void savesAValidEntityTypeAndRejectsAnInvalidOne() {
        ResponseEntity<Map<String, Object>> saved = create("customer_kyc.entity.yaml", "ENTITY_TYPE", kyc);
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody().get("kind")).isEqualTo("ENTITY_TYPE");

        ResponseEntity<Map<String, Object>> invalid = create("broken.entity.yaml", "ENTITY_TYPE",
                kyc.replace("KYC-${country}-${seq:6}", "KYC-${nope}-${seq:6}").replace("customer_kyc", "other"));
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(issues(invalid)).anyMatch(issue -> "/business_key/template".equals(issue.get("path")));

        // The same YAML as a plain resource is stored without any check: nothing changes for other kinds.
        assertThat(create("notes.yaml", "RESOURCE", "not: [an entity type").getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void keyIsUniquePerProjectAndReplacingKeepsItsOwnKey() {
        ResponseEntity<Map<String, Object>> saved = create("customer_kyc.entity.yaml", "ENTITY_TYPE", kyc);
        String id = (String) saved.getBody().get("id");
        ResponseEntity<Map<String, Object>> duplicate = create("copy.entity.yaml", "ENTITY_TYPE", kyc);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(issues(duplicate)).anyMatch(issue -> "/metadata/key".equals(issue.get("path")));

        long revision = Long.parseLong(saved.getHeaders().getETag().replace("\"", ""));
        ResponseEntity<Map<String, Object>> replaced = rest.exchange(
                "/v1/projects/" + projectId + "/resources/" + id, HttpMethod.PUT,
                new HttpEntity<>(Map.of("expectedRevision", revision, "contentType", "application/yaml",
                        "contentBase64", b64(kyc.replace("Customer KYC file", "Customer KYC record"))), alice), MAP);
        assertThat(replaced.getStatusCode()).isEqualTo(HttpStatus.OK);

        long next = Long.parseLong(replaced.getHeaders().getETag().replace("\"", ""));
        ResponseEntity<Map<String, Object>> broken = rest.exchange(
                "/v1/projects/" + projectId + "/resources/" + id, HttpMethod.PUT,
                new HttpEntity<>(Map.of("expectedRevision", next, "contentType", "application/yaml",
                        "contentBase64", b64(kyc.replace("fields: [risk_level]", "fields: [missing]"))), alice), MAP);
        assertThat(broken.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aplValidateChecksEntityTypesWithoutSaving() {
        ResponseEntity<Map<String, Object>> valid = validate(kyc, null, null);
        assertThat(valid.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(valid.getBody()).containsEntry("valid", true).containsEntry("kind", "ENTITY_TYPE")
                .containsEntry("entityTypeKey", "customer_kyc");
        assertThat(valid.getBody().get("processKey")).isNull();

        ResponseEntity<Map<String, Object>> schema = validate(kyc.replace("type: file", "type: blob"), null, null);
        assertThat(schema.getBody()).containsEntry("valid", false);
        assertThat(issues(schema)).anyMatch(issue -> EntityTypeService.SCHEMA_CODE.equals(issue.get("code"))
                && "/fields/5/type".equals(issue.get("path")));

        ResponseEntity<Map<String, Object>> rule = validate(kyc.replace("KYC-${country}", "KYC-${full_name}"),
                null, null);
        assertThat(issues(rule)).anyMatch(issue -> EntityTypeService.RULE_CODE.equals(issue.get("code"))
                && String.valueOf(issue.get("message")).contains("pii"));

        String id = (String) create("customer_kyc.entity.yaml", "ENTITY_TYPE", kyc).getBody().get("id");
        ResponseEntity<Map<String, Object>> clash = validate(kyc, projectId, null);
        assertThat(clash.getBody()).containsEntry("valid", false);
        assertThat(issues(clash)).anyMatch(issue -> EntityTypeService.DUPLICATE_CODE.equals(issue.get("code")));
        assertThat(validate(kyc, projectId, id).getBody()).containsEntry("valid", true);
    }

    @Test
    void aplValidationIsUnchangedForProcesses() {
        String apl = """
                version: abada.io/v1
                metadata: { key: hello, name: Hello }
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: done }
                    - { id: done, type: end }
                """;
        ResponseEntity<Map<String, Object>> response = validate(apl, null, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("kind", "PROCESS").containsEntry("processKey", "hello");
        assertThat(response.getBody().get("entityTypeKey")).isNull();
    }
}
