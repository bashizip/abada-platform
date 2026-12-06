package com.abada.engine.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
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
import org.springframework.test.context.ActiveProfiles;

/**
 * Git sync G1 over HTTP: a folder zipped by hand imports into Studio, deploys
 * with its form pinned, exports back to the same files, and a stale import
 * answers the usual 409.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class ProjectArchiveApiTest {
    @Autowired private TestRestTemplate rest;
    @Autowired private AbadaEngine engine;
    @Autowired private DatabaseTestHelper database;

    private String projectId;

    @BeforeEach
    void emptyProject() {
        database.cleanup();
        engine.clearMemory();
        ResponseEntity<Map<String, Object>> created = rest.exchange("/v1/projects", HttpMethod.POST,
                new HttpEntity<>(Map.of("slug", "suppliers", "name", "Suppliers", "description", ""), json("alice")),
                new ParameterizedTypeReference<>() {});
        projectId = (String) created.getBody().get("id");
    }

    @Test
    void aLocalFolderImportsDeploysWithItsFormAndExportsBack() throws Exception {
        Map<String, byte[]> local = new TreeMap<>();
        local.put("processes/supplier-onboarding.apl.yaml", resource("apl/supplier-onboarding.apl.yaml"));
        local.put("forms/supplier-onboarding.json", resource("apl/forms/supplier-onboarding.json"));
        local.put("README.md", "# suppliers\n".getBytes(StandardCharsets.UTF_8));

        ResponseEntity<Map<String, Object>> dryRun = importZip(zip(local), true);
        assertThat(dryRun.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dryRun.getBody()).containsEntry("applied", false);

        ResponseEntity<Map<String, Object>> imported = importZip(zip(local), false);
        assertThat(imported.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(imported.getBody()).containsEntry("applied", true).containsEntry("ignored", List.of("README.md"));

        ResponseEntity<List<Map<String, Object>>> documents = rest.exchange("/v1/projects/{p}/documents",
                HttpMethod.GET, new HttpEntity<>(json("alice")), new ParameterizedTypeReference<>() {}, projectId);
        Map<String, Object> document = documents.getBody().get(0);
        HttpHeaders deployHeaders = json("alice");
        deployHeaders.setIfMatch("\"" + document.get("revision") + "\"");
        ResponseEntity<Map<String, Object>> deployed = rest.exchange("/v1/projects/{p}/documents/{d}/deploy",
                HttpMethod.POST, new HttpEntity<>(deployHeaders), new ParameterizedTypeReference<>() {},
                projectId, document.get("id"));
        assertThat(deployed.getStatusCode()).as("deploy pins the imported form").isEqualTo(HttpStatus.OK);

        ResponseEntity<byte[]> export = rest.exchange("/v1/projects/{p}/export", HttpMethod.GET,
                new HttpEntity<>(json("alice")), byte[].class, projectId);
        assertThat(export.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(export.getHeaders().getContentType()).hasToString("application/zip");
        assertThat(export.getHeaders().getContentDisposition().getFilename()).isEqualTo("suppliers.zip");
        Map<String, byte[]> exported = unzip(export.getBody());
        assertThat(exported.keySet()).containsExactly("abada.project.yaml", "forms/supplier-onboarding.json",
                "processes/supplier-onboarding.apl.yaml");
        assertThat(exported.get("forms/supplier-onboarding.json"))
                .isEqualTo(local.get("forms/supplier-onboarding.json"));

        // Edit in Studio, then import a folder that changed the same process: 409, nothing written.
        Map<String, byte[]> edited = new TreeMap<>(exported);
        String source = new String(exported.get("processes/supplier-onboarding.apl.yaml"), StandardCharsets.UTF_8);
        edited.put("processes/supplier-onboarding.apl.yaml",
                source.replaceFirst("name: .*", "name: Edited in Git").getBytes(StandardCharsets.UTF_8));
        ResponseEntity<Map<String, Object>> current = rest.exchange("/v1/projects/{p}/documents/{d}",
                HttpMethod.GET, new HttpEntity<>(json("alice")), new ParameterizedTypeReference<>() {},
                projectId, document.get("id"));
        HttpHeaders save = json("alice");
        save.setIfMatch("\"" + current.getBody().get("revision") + "\"");
        ResponseEntity<Map<String, Object>> saved = rest.exchange("/v1/projects/{p}/documents/{d}", HttpMethod.PUT,
                new HttpEntity<>(Map.of("description", "", "aplSource",
                        source.replaceFirst("name: .*", "name: Edited in Studio")), save),
                new ParameterizedTypeReference<>() {}, projectId, document.get("id"));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map<String, Object>> conflict = importZip(zip(edited), false);
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getBody()).containsEntry("code", "CONCURRENT_MODIFICATION");
        assertThat(conflict.getBody().toString()).contains("processes/supplier-onboarding.apl.yaml");
    }

    @Test
    void aNonZipUploadIsABadRequest() {
        ResponseEntity<Map<String, Object>> response = importZip("plain text".getBytes(StandardCharsets.UTF_8), false);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private ResponseEntity<Map<String, Object>> importZip(byte[] zip, boolean dryRun) {
        HttpHeaders headers = json("alice");
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        return rest.exchange("/v1/projects/{p}/import?dryRun={d}", HttpMethod.POST, new HttpEntity<>(zip, headers),
                new ParameterizedTypeReference<>() {}, projectId, dryRun);
    }

    private static byte[] zip(Map<String, byte[]> files) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static Map<String, byte[]> unzip(byte[] archive) throws Exception {
        Map<String, byte[]> files = new TreeMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!entry.isDirectory()) files.put(entry.getName(), zip.readAllBytes());
            }
        }
        return files;
    }

    private static byte[] resource(String path) throws Exception {
        try (InputStream input = ProjectArchiveApiTest.class.getClassLoader().getResourceAsStream(path)) {
            return input.readAllBytes();
        }
    }

    private static HttpHeaders json(String user) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", user);
        headers.set("X-Groups", "procurement");
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
