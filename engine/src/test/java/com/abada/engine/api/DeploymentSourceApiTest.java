package com.abada.engine.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.project.ProjectConstants;
import com.abada.engine.util.DatabaseTestHelper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/** G2: a deployment may carry the Git repository, ref and commit it was built from. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class DeploymentSourceApiTest {
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String NEXT_SHA = "89abcdef0123456789abcdef0123456789abcdef";
    private static final String REPOSITORY = "https://github.com/acme/loans.git";

    @Autowired private TestRestTemplate rest;
    @Autowired private AbadaEngine engine;
    @Autowired private DatabaseTestHelper database;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        engine.clearMemory();
        database.cleanup();
    }

    @Test
    void aDeploymentWithoutSourceAnswersAndStoresAsBefore() {
        ResponseEntity<Map> response = deploy(apl("abada:desk"), Map.of());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).doesNotContainKey("source");
        String key = (String) response.getBody().get("processDefinitionId");

        Map<String, Object> version = versions(key).getFirst();
        assertThat(version).doesNotContainKey("source");
        assertThat(jdbc.queryForList("select source_repository, source_ref, source_commit from process_definitions"
                + " where process_key = ?", key)).singleElement()
                .satisfies(row -> assertThat(row.values()).containsOnlyNulls());
        assertThat(lastDeployAudit()).doesNotContain("source");
    }

    @Test
    void aDeploymentWithSourceRecordsItOnTheVersionAndInTheAudit() {
        ResponseEntity<Map> response = deploy(apl("abada:desk"),
                Map.of("sourceRepository", REPOSITORY, "sourceRef", "refs/heads/main", "sourceCommit", SHA.toUpperCase()));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("source")).isEqualTo(
                Map.of("repository", REPOSITORY, "ref", "refs/heads/main", "commit", SHA));
        String key = (String) response.getBody().get("processDefinitionId");

        assertThat(versions(key).getFirst().get("source")).isEqualTo(
                Map.of("repository", REPOSITORY, "ref", "refs/heads/main", "commit", SHA));
        assertThat(lastDeployAudit()).contains("\"sourceCommit\":\"" + SHA + "\"", REPOSITORY, "refs/heads/main");
    }

    @Test
    void anUnchangedRedeployKeepsTheVersionAndTheCommitItWasCreatedFrom() {
        String key = (String) deploy(apl("abada:desk"), Map.of("sourceCommit", SHA)).getBody().get("processDefinitionId");
        ResponseEntity<Map> same = deploy(apl("abada:desk"), Map.of("sourceCommit", NEXT_SHA));
        assertThat(same.getBody().get("version")).isEqualTo(1);
        assertThat(((Map<?, ?>) same.getBody().get("source")).get("commit")).isEqualTo(SHA);

        ResponseEntity<Map> changed = deploy(apl("abada:desk-2"), Map.of("sourceCommit", NEXT_SHA));
        assertThat(changed.getBody().get("version")).isEqualTo(2);
        List<Map<String, Object>> versions = versions(key);
        assertThat(versions).extracting(version -> (Object) ((Map<?, ?>) version.get("source")).get("commit"))
                .containsExactly(NEXT_SHA, SHA);
    }

    @Test
    void anInvalidSourceIsRefusedAndNothingIsDeployed() {
        for (Map<String, String> source : List.of(Map.of("sourceCommit", "not-a-sha"),
                Map.of("sourceRef", "main"),
                Map.of("sourceRepository", "https://x-access-token:ghs_secret@github.com/acme/loans.git",
                        "sourceCommit", SHA))) {
            ResponseEntity<Map> response = deploy(apl("abada:desk"), source);
            assertThat(response.getStatusCode()).as(source.toString()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(jdbc.queryForObject("select count(*) from process_definitions where project_id = ?",
                Integer.class, ProjectConstants.DEFAULT_PROJECT_ID)).isZero();
        assertThat(jdbc.queryForList("select details_json from admin_audit_events", String.class))
                .noneMatch(details -> details != null && details.contains("ghs_secret"));
    }

    private ResponseEntity<Map> deploy(String source, Map<String, String> params) {
        HttpHeaders headers = headers();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new ByteArrayResource(source.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "router.apl.yaml"; }
        });
        params.forEach(body::add);
        return rest.postForEntity("/v1/processes/deploy", new HttpEntity<>(body, headers), Map.class);
    }

    private List<Map<String, Object>> versions(String key) {
        ResponseEntity<List<Map<String, Object>>> response = rest.exchange(
                "/v1/projects/" + ProjectConstants.DEFAULT_PROJECT_ID + "/processes/" + key + "/versions",
                HttpMethod.GET, new HttpEntity<>(headers()), new ParameterizedTypeReference<>() {});
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private String lastDeployAudit() {
        return jdbc.queryForObject("select details_json from admin_audit_events where action = 'process.deploy'"
                + " order by id desc limit 1", String.class);
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", "ci-bot");
        headers.set("X-Groups", "abada-admin");
        return headers;
    }

    private static String apl(String service) {
        return """
                version: abada.io/v1
                metadata:
                  name: Source Router
                flow:
                  entry: start
                  nodes:
                    - id: start
                      type: webhook
                      next: work
                    - id: work
                      type: engine-task
                      service: %s
                      next: end
                    - id: end
                      type: end
                """.formatted(service);
    }
}
