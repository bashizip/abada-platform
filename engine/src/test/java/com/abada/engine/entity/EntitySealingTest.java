package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.TaskManager;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * B2 exit demo on H2: {@code kyc_onboarding} ends and produces
 * {@code KYC-CD-000001} v1, signed; verify passes; a manual SQL edit is
 * detected. Also: the deployment checks the mapping against the type, a
 * failed or cancelled instance creates nothing, values that break the type
 * fail the completing command, and pii values are stored encrypted.
 * The PostgreSQL append-only triggers are covered by {@code PostgresEntityTest}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class EntitySealingTest {
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST =
            new ParameterizedTypeReference<>() {};

    @Autowired private TestRestTemplate rest;
    @Autowired private AbadaEngine engine;
    @Autowired private TaskManager tasks;
    @Autowired private DatabaseTestHelper database;
    @Autowired private JdbcTemplate jdbc;

    private String projectId;

    @BeforeEach
    void projectWithTheKycType() throws Exception {
        database.cleanup();
        engine.clearMemory();
        ResponseEntity<Map<String, Object>> created = rest.exchange("/v1/projects", HttpMethod.POST,
                new HttpEntity<>(Map.of("slug", "kyc-" + System.nanoTime(), "name", "KYC", "description", ""),
                        headers("alice")), MAP);
        projectId = (String) created.getBody().get("id");
        ResponseEntity<List<Map<String, Object>>> tree = rest.exchange("/v1/projects/{p}/tree", HttpMethod.GET,
                new HttpEntity<>(headers("alice")), LIST, projectId);
        String resources = tree.getBody().stream()
                .filter(node -> "FOLDER".equals(node.get("kind")) && "resources".equals(node.get("name")))
                .map(node -> (String) node.get("id")).findFirst().orElseThrow();
        ResponseEntity<Map<String, Object>> stored = rest.exchange("/v1/projects/{p}/resources", HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "customer_kyc.entity.yaml", "folderId", resources, "kind",
                        "ENTITY_TYPE", "contentType", "application/yaml", "contentBase64",
                        Base64.getEncoder().encodeToString(resource("entity/customer_kyc.entity.yaml"))),
                        headers("alice")), MAP, projectId);
        assertThat(stored.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void completingTheOnboardingSealsASignedVerifiableEntity() throws Exception {
        engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-onboarding.apl.yaml")));
        String instanceId = start("Amina Kabila", "CD");
        assertThat(entities()).isEmpty();

        assertThat(complete(instanceId, Map.of("risk_level", "medium")).getStatusCode()).isEqualTo(HttpStatus.OK);

        List<Map<String, Object>> listed = entities();
        assertThat(listed).singleElement().satisfies(entity -> assertThat(entity)
                .containsEntry("businessKey", "KYC-CD-000001").containsEntry("typeKey", "customer_kyc")
                .containsEntry("status", "ACTIVE").containsEntry("headVersion", 1)
                .containsEntry("createdByInstanceId", instanceId));
        String entityId = (String) listed.getFirst().get("id");

        Map<String, Object> version = get("/v1/projects/{p}/entities/{e}/versions/1", entityId);
        @SuppressWarnings("unchecked")
        Map<String, Object> content = (Map<String, Object>) version.get("content");
        assertThat(content).containsEntry("format", "abada.entity.v1");
        assertThat(content.get("data")).isEqualTo(Map.of("full_name", "Amina Kabila", "country", "CD",
                "address", Map.of("street", "12 avenue du Fleuve", "city", "Kinshasa"),
                "risk_level", "medium", "status", "active"));
        @SuppressWarnings("unchecked")
        Map<String, Object> system = (Map<String, Object>) content.get("system");
        assertThat(system).containsEntry("instance_id", instanceId)
                .containsEntry("process_key", "kyc_onboarding").containsEntry("process_version", 1);
        assertThat(version.get("keyId")).asString().startsWith("ed25519-");

        // pii fields are stored encrypted; the hash covers the ciphertext.
        String stored = jdbc.queryForObject("SELECT content_json FROM entity_versions WHERE entity_id = ?",
                String.class, entityId);
        assertThat(stored).doesNotContain("Amina").doesNotContain("Fleuve").contains("\"$pii\"").contains("\"CD\"");

        Map<String, Object> verified = get("/v1/projects/{p}/entities/{e}/verify", entityId);
        assertThat(verified).containsEntry("valid", true);
        assertThat((List<?>) verified.get("problems")).isEmpty();

        // The lineage, the outbox event (no field values) and the history entry.
        assertThat(jdbc.queryForObject("SELECT role FROM entity_links WHERE entity_id = ?", String.class, entityId))
                .isEqualTo("CREATED_BY");
        String event = jdbc.queryForObject("SELECT payload_json FROM outbox_events WHERE event_type = 'entity.created'"
                + " AND aggregate_id = ?", String.class, entityId);
        assertThat(event).contains("KYC-CD-000001").doesNotContain("Amina").doesNotContain("medium");

        // A manual SQL edit of the stored version is detected.
        jdbc.update("UPDATE entity_versions SET content_json = REPLACE(content_json, '\"medium\"', '\"low\"')"
                + " WHERE entity_id = ?", entityId);
        Map<String, Object> tampered = get("/v1/projects/{p}/entities/{e}/verify", entityId);
        assertThat(tampered).containsEntry("valid", false);
        assertThat((List<?>) tampered.get("problems")).anySatisfy(problem ->
                assertThat(problem).asString().contains("content does not match its hash"));
    }

    @Test
    void theSequenceNumbersEntitiesAndTheKeyIsUnique() throws Exception {
        engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-onboarding.apl.yaml")));
        complete(start("A", "CD"), Map.of("risk_level", "low"));
        complete(start("B", "BE"), Map.of("risk_level", "high"));
        assertThat(entities()).extracting(entity -> entity.get("businessKey"))
                .containsExactlyInAnyOrder("KYC-CD-000001", "KYC-BE-000002");
        ResponseEntity<List<Map<String, Object>>> keys = rest.exchange("/v1/projects/{p}/entities/signing-keys",
                HttpMethod.GET, new HttpEntity<>(headers("alice")), LIST, projectId);
        assertThat(keys.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(keys.getBody()).isNotEmpty().allSatisfy(key -> assertThat(key)
                .containsEntry("algorithm", "Ed25519").containsKey("publicKey").doesNotContainKey("privateKeyEnc"));
    }

    @Test
    void valuesThatBreakTheTypeFailTheCompletionAndSealNothing() throws Exception {
        engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-onboarding.apl.yaml")));
        String instanceId = start("Amina Kabila", "Congo");   // country must match ^[A-Z]{2}$
        ResponseEntity<Map<String, Object>> refused = complete(instanceId, Map.of("risk_level", "medium"));
        assertThat(refused.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(String.valueOf(refused.getBody())).contains("country");
        assertThat(entities()).isEmpty();
        assertThat(engine.getProcessInstanceById(instanceId).getActiveTokens()).containsExactly("review");
    }

    @Test
    void aCancelledInstanceCreatesNoEntity() throws Exception {
        engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-onboarding.apl.yaml")));
        String instanceId = start("Amina Kabila", "CD");
        engine.cancelProcessInstance(instanceId, "applicant withdrew");
        assertThat(entities()).isEmpty();
    }

    @Test
    void theDeploymentChecksTheMappingAgainstTheType() throws Exception {
        String source = new String(resource("apl/kyc-onboarding.apl.yaml"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> deploy(source.replace("      country: ${applicant.country}\n", "")))
                .isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("required field 'country'");
        assertThatThrownBy(() -> deploy(source.replace("status: ${\"active\"}", "nickname: ${\"x\"}")))
                .isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("'nickname' is not a field");
        assertThatThrownBy(() -> deploy(source.replace("type: customer_kyc", "type: supplier_file")))
                .isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("does not exist in this project");
        assertThatThrownBy(() -> deploy(source.replace("mode: create", "mode: change")))
                .isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("not available yet");
        // A process without metadata.entity deploys and runs as before: no type pinned, no entity.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM entity_types WHERE project_id = ?", Integer.class,
                projectId)).isZero();
    }

    @Test
    void anUnchangedTypeIsPinnedOnceAndAChangedOneGetsANewVersion() throws Exception {
        engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-onboarding.apl.yaml")));
        String source = new String(resource("apl/kyc-onboarding.apl.yaml"), StandardCharsets.UTF_8);
        deploy(source.replace("name: KYC onboarding", "name: KYC onboarding v2"));
        assertThat(jdbc.queryForObject("SELECT MAX(version) FROM entity_types WHERE project_id = ?"
                + " AND type_key = 'customer_kyc'", Integer.class, projectId)).isEqualTo(1);
    }

    private void deploy(String source) {
        engine.deploy(projectId, new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)));
    }

    private String start(String name, String country) {
        return engine.startProcess(projectId, "kyc_onboarding", "alice", Map.of("applicant", Map.of(
                "name", name, "country", country,
                "address", Map.of("street", "12 avenue du Fleuve", "city", "Kinshasa")))).getId();
    }

    private ResponseEntity<Map<String, Object>> complete(String instanceId, Map<String, Object> values) {
        String taskId = tasks.getTasksForProcessInstance(instanceId).getFirst().getId();
        return rest.exchange("/v1/projects/{p}/tasks/{t}/complete", HttpMethod.POST,
                new HttpEntity<>(values, headers("alice")), MAP, projectId, taskId);
    }

    private List<Map<String, Object>> entities() {
        return rest.exchange("/v1/projects/{p}/entities?type=customer_kyc", HttpMethod.GET,
                new HttpEntity<>(headers("alice")), LIST, projectId).getBody();
    }

    private Map<String, Object> get(String path, String entityId) {
        ResponseEntity<Map<String, Object>> response = rest.exchange(path, HttpMethod.GET,
                new HttpEntity<>(headers("alice")), MAP, projectId, entityId);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private static byte[] resource(String name) throws Exception {
        try (InputStream in = EntitySealingTest.class.getClassLoader().getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }

    private static HttpHeaders headers(String user) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", user);
        headers.set("X-Groups", "kyc,abada-task-user");
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
