package com.abada.engine.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.api.ApiException;
import com.abada.engine.dto.ProjectTreeNodeDTO;
import com.abada.engine.persistence.entity.PrincipalEntity;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.persistence.entity.ProjectProcessDocumentEntity;
import com.abada.engine.persistence.entity.ProjectResourceEntity;
import com.abada.engine.persistence.repository.PrincipalRepository;
import com.abada.engine.persistence.repository.ProjectProcessDocumentRepository;
import com.abada.engine.project.ProjectArchiveService.Action;
import com.abada.engine.project.ProjectArchiveService.Entry;
import com.abada.engine.project.ProjectArchiveService.ExportedProject;
import com.abada.engine.project.ProjectArchiveService.ImportResult;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;

/** Git sync G1: project folder export and import (m6-task-specs.md, G1 acceptance). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class ProjectArchiveIntegrationTest {
    private static final String FORM_V1 = "{\"title\":\"Approve\",\"fields\":[]}\n";
    private static final String FORM_V2 = "{\"title\":\"Approve the loan\",\"fields\":[]}\n";

    @Autowired ProjectService projects;
    @Autowired ProjectDocumentService documents;
    @Autowired ProjectTreeService trees;
    @Autowired ProjectArchiveService archives;
    @Autowired ProjectProcessDocumentRepository documentRepository;
    @Autowired PrincipalRepository principals;
    @Autowired DatabaseTestHelper database;

    private PrincipalEntity owner;

    @BeforeEach
    void setUp() {
        database.cleanup();
        owner = principal("owner", "owner-subject");
        IdentityContext.set(new Identity(owner.getId(), owner.getUsername(), List.of()));
    }

    @AfterEach
    void clearIdentity() { IdentityContext.clear(); }

    @Test
    void exportImportIntoAnEmptyProjectAndExportAgainGivesTheSameBytes() {
        String source = seededProject("loans");
        ExportedProject first = archives.export(source, false);

        assertThat(first.files().keySet()).containsExactly(
                "abada.project.yaml",
                "forms/approve.json",
                "media/logo.bin",
                "processes/lending/loan.apl.yaml",
                "processes/triage.apl.yaml");
        assertThat(text(first, "processes/triage.apl.yaml")).endsWith("end\n").doesNotEndWith("\n\n");
        String manifest = text(first, "abada.project.yaml");
        assertThat(manifest).contains("format: \"abada-project/v1\"", "name: \"Loans\"",
                "  - \"processes/empty\"", "  - \"processes/lending\"",
                "  \"forms/approve.json\":\n    kind: \"FORM\"\n    contentType: \"application/json\"",
                "    key: \"loan\"\n    description: \"Loan approval\"");
        assertThat(manifest).doesNotContain("old_one");

        String target = projects.create("loans-copy", "Loans", "Lending processes").getId();
        ImportResult result = archives.importFiles(target, first.files(), first.folders(), false);
        assertThat(result.applied()).isTrue();
        assertThat(result.entries()).extracting(Entry::action).containsOnly(Action.CREATE);
        assertThat(result.createdFolders()).containsExactly("processes/empty", "processes/lending");

        ExportedProject second = archives.export(target, false);
        assertSameFiles(second, first);
        assertThat(ProjectArchiveZip.write(second)).isEqualTo(ProjectArchiveZip.write(first));

        var form = trees.lookupForm(target, "approve").orElseThrow();
        assertThat(form.getKind()).isEqualTo(ProjectResourceEntity.Kind.FORM);
        assertThat(documentRepository.findByProjectIdAndProcessKey(target, "loan").orElseThrow().getDescription())
                .isEqualTo("Loan approval");
    }

    @Test
    void archivedDocumentsAreExportedOnlyOnRequestAndKeepTheirStatus() {
        String source = seededProject("archived");
        ExportedProject withArchived = archives.export(source, true);
        assertThat(withArchived.files()).containsKey("processes/old_one.apl.yaml");
        assertThat(text(withArchived, "abada.project.yaml")).contains("    archived: true\n");

        String target = projects.create("archived-copy", "Loans", "Lending processes").getId();
        archives.importFiles(target, withArchived.files(), withArchived.folders(), false);
        assertThat(documentRepository.findByProjectIdAndProcessKey(target, "old_one").orElseThrow().getStatus())
                .isEqualTo(ProjectProcessDocumentEntity.Status.ARCHIVED);
        assertSameFiles(archives.export(target, true), withArchived);
        assertThat(archives.export(target, false).files()).doesNotContainKey("processes/old_one.apl.yaml");
    }

    @Test
    void importOverADocumentEditedInStudioSinceTheExportIsRefusedAndWritesNothing() {
        String project = seededProject("conflict");
        ExportedProject exported = archives.export(project, false);

        var document = documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow();
        documents.save(project, document.getId(), document.getEntityVersion(), "Loan approval",
                apl("loan", "Loan edited in Studio"));
        long revisionAfterStudioEdit = documentRepository.findById(document.getId()).orElseThrow()
                .getEntityVersion();

        Map<String, byte[]> edited = new TreeMap<>(exported.files());
        edited.put("processes/lending/loan.apl.yaml", bytes(apl("loan", "Loan edited in Git")));
        edited.put("forms/approve.json", bytes(FORM_V2));

        assertThatThrownBy(() -> archives.importFiles(project, edited, exported.folders(), false))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.details().get("conflicts").toString())
                            .contains("processes/lending/loan.apl.yaml")
                            .doesNotContain("forms/approve.json");
                });

        var after = documentRepository.findById(document.getId()).orElseThrow();
        assertThat(after.getEntityVersion()).isEqualTo(revisionAfterStudioEdit);
        assertThat(after.getAplSource()).contains("Loan edited in Studio");
        assertThat(new String(trees.lookupForm(project, "approve").orElseThrow().getContent(),
                StandardCharsets.UTF_8)).isEqualTo(FORM_V1);
    }

    @Test
    void anUnchangedExportKeepsStudioEditsAndAFolderEditSavesANewRevision() {
        String project = seededProject("three-way");
        ExportedProject exported = archives.export(project, false);
        var triage = documentRepository.findByProjectIdAndProcessKey(project, "triage").orElseThrow();
        documents.save(project, triage.getId(), triage.getEntityVersion(), "", apl("triage", "Triage v2"));

        Map<String, byte[]> edited = new TreeMap<>(exported.files());
        edited.put("processes/lending/loan.apl.yaml", bytes(apl("loan", "Loan edited in Git")));
        var loanBefore = documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow();

        ImportResult result = archives.importFiles(project, edited, exported.folders(), false);
        assertThat(action(result, "processes/triage.apl.yaml")).isEqualTo(Action.KEEP_STUDIO);
        assertThat(action(result, "processes/lending/loan.apl.yaml")).isEqualTo(Action.UPDATE);
        assertThat(action(result, "forms/approve.json")).isEqualTo(Action.UNCHANGED);

        var loanAfter = documentRepository.findById(loanBefore.getId()).orElseThrow();
        assertThat(loanAfter.getAplSource()).contains("Loan edited in Git");
        assertThat(loanAfter.getEntityVersion()).isGreaterThan(loanBefore.getEntityVersion());
        assertThat(loanAfter.getLastSavedBy()).isEqualTo("owner");
        assertThat(documentRepository.findById(triage.getId()).orElseThrow().getAplSource()).contains("Triage v2");

        // A fresh export is the new base: importing it again changes nothing.
        ExportedProject fresh = archives.export(project, false);
        ImportResult again = archives.importFiles(project, fresh.files(), fresh.folders(), false);
        assertThat(again.entries()).extracting(Entry::action).containsOnly(Action.UNCHANGED);
    }

    @Test
    void aFormEditedInTheDesignerChangesOnlyItsFileAndItsManifestFingerprint() {
        String project = seededProject("forms");
        ExportedProject before = archives.export(project, false);
        var form = trees.lookupForm(project, "approve").orElseThrow();
        trees.replaceResource(project, form.getId(), form.getEntityVersion(), "application/json", bytes(FORM_V2));
        ExportedProject after = archives.export(project, false);

        Set<String> changed = new TreeSet<>();
        before.files().forEach((path, content) -> {
            if (!java.util.Arrays.equals(content, after.files().get(path))) changed.add(path);
        });
        assertThat(changed).containsExactly("abada.project.yaml", "forms/approve.json");
        List<String> manifestBefore = text(before, "abada.project.yaml").lines().toList();
        List<String> manifestAfter = text(after, "abada.project.yaml").lines().toList();
        assertThat(manifestAfter).hasSameSizeAs(manifestBefore);
        int differing = 0;
        for (int line = 0; line < manifestBefore.size(); line++) {
            if (!manifestBefore.get(line).equals(manifestAfter.get(line))) {
                differing++;
                assertThat(manifestAfter.get(line)).startsWith("    fingerprint: ");
            }
        }
        assertThat(differing).isEqualTo(1);
    }

    @Test
    void movingANodeOnTheCanvasChangesOnlyItsLayoutLine() {
        String project = seededProject("layout");
        ExportedProject before = archives.export(project, false);
        var triage = documentRepository.findByProjectIdAndProcessKey(project, "triage").orElseThrow();
        documents.save(project, triage.getId(), triage.getEntityVersion(), "",
                apl("triage", "Triage").replace("ui: { x: 40, y: 80 }", "ui: { x: 240, y: 80 }"));
        ExportedProject after = archives.export(project, false);

        List<String> was = text(before, "processes/triage.apl.yaml").lines().toList();
        List<String> now = text(after, "processes/triage.apl.yaml").lines().toList();
        assertThat(now).hasSameSizeAs(was);
        List<String> changed = new java.util.ArrayList<>();
        for (int line = 0; line < was.size(); line++) {
            if (!was.get(line).equals(now.get(line))) changed.add(now.get(line).strip());
        }
        assertThat(changed).containsExactly("ui: { x: 240, y: 80 }");
    }

    @Test
    void dryRunReportsThePlanAndWritesNothing() {
        String source = seededProject("dry");
        ExportedProject exported = archives.export(source, false);
        String target = projects.create("dry-target", "Loans", "Lending processes").getId();

        ImportResult plan = archives.importFiles(target, exported.files(), exported.folders(), true);
        assertThat(plan.applied()).isFalse();
        assertThat(plan.entries()).hasSize(4).extracting(Entry::action).containsOnly(Action.CREATE);
        assertThat(documentRepository.countByProjectId(target)).isZero();
        assertThat(find(trees.tree(target), "processes").children()).isEmpty();
    }

    @Test
    void repositoryFilesOutsideTheProjectTreeAreIgnoredAndUnsafePathsRefused() {
        String project = projects.create("repo", "Repo", "").getId();
        Map<String, byte[]> files = new HashMap<>();
        files.put("README.md", bytes("# my processes\n"));
        files.put(".git/config", bytes("[core]\n"));
        files.put(".github/workflows/deploy.yml", bytes("on: push\n"));
        files.put("processes/.DS_Store", bytes("x"));
        files.put("processes/triage.apl.yaml", bytes(apl("triage", "Triage")));
        files.put("forms/approve.json", bytes(FORM_V1));
        files.put("resources/schemas/lead.json", bytes("{}\n"));

        ImportResult result = archives.importFiles(project, files, Set.of(), false);
        assertThat(result.ignored()).containsExactly(".git/config", ".github/workflows/deploy.yml", "README.md",
                "processes/.DS_Store");
        assertThat(result.entries()).extracting(Entry::path).containsExactly("forms/approve.json",
                "processes/triage.apl.yaml", "resources/schemas/lead.json");
        assertThat(trees.lookupForm(project, "approve")).isPresent();

        for (String unsafe : List.of("../escape.apl.yaml", "/etc/passwd", "processes/../../x", "forms\\a.json")) {
            assertThatThrownBy(() -> archives.importFiles(project, Map.of(unsafe, bytes("x")), Set.of(), false))
                    .isInstanceOfSatisfying(ApiException.class,
                            error -> assertThat(error.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
    }

    @Test
    void invalidAplIsRefusedWithItsPathBeforeAnythingIsWritten() {
        String project = projects.create("invalid", "Invalid", "").getId();
        Map<String, byte[]> files = new TreeMap<>();
        files.put("forms/approve.json", bytes(FORM_V1));
        files.put("processes/broken.apl.yaml", bytes("version: abada.io/v1\nmetadata: {}\n"));
        assertThatThrownBy(() -> archives.importFiles(project, files, Set.of(), false))
                .isInstanceOf(ApiException.class).hasMessageContaining("processes/broken.apl.yaml");
        assertThat(trees.lookupForm(project, "approve")).isEmpty();
    }

    @Test
    void anExistingDocumentTheFolderHasNoRecordOfIsAConflictUnlessIdentical() {
        String project = seededProject("no-base");
        Map<String, byte[]> files = new TreeMap<>();
        files.put("processes/triage.apl.yaml", bytes(apl("triage", "Triage")));
        assertThat(archives.importFiles(project, files, Set.of(), true).entries())
                .extracting(Entry::action).containsExactly(Action.UNCHANGED);

        files.put("processes/triage.apl.yaml", bytes(apl("triage", "Other triage")));
        assertThatThrownBy(() -> archives.importFiles(project, files, Set.of(), false))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void viewersCanExportButNotImport() {
        String project = seededProject("roles");
        PrincipalEntity viewer = principal("viewer", "viewer-subject");
        projects.putMember(project, viewer.getId(), null, Set.of(Role.VIEWER), Set.of(), Set.of());
        IdentityContext.set(new Identity(viewer.getId(), viewer.getUsername(), List.of()));

        ExportedProject exported = archives.export(project, false);
        assertThat(exported.files()).containsKey("processes/triage.apl.yaml");
        assertThatThrownBy(() -> archives.importFiles(project, exported.files(), exported.folders(), false))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void zipArchivesAreReproducibleAndARepositoryTopFolderIsStripped() throws Exception {
        String project = seededProject("zip");
        ExportedProject exported = archives.export(project, false);
        byte[] zip = ProjectArchiveZip.write(exported);
        assertThat(ProjectArchiveZip.write(archives.export(project, false))).isEqualTo(zip);

        var read = ProjectArchiveZip.read(new ByteArrayInputStream(zip), 1 << 20, 100);
        assertThat(read.files().keySet()).isEqualTo(exported.files().keySet());
        assertThat(read.folders()).contains("processes/empty", "tests");

        ByteArrayOutputStream wrapped = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(wrapped)) {
            for (var file : exported.files().entrySet()) {
                out.putNextEntry(new ZipEntry("my-repo/" + file.getKey()));
                out.write(file.getValue());
                out.closeEntry();
            }
        }
        var stripped = ProjectArchiveZip.read(new ByteArrayInputStream(wrapped.toByteArray()), 1 << 20, 100);
        assertThat(stripped.files().keySet()).isEqualTo(exported.files().keySet());

        assertThatThrownBy(() -> ProjectArchiveZip.read(new ByteArrayInputStream(zip), 10, 100))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.status()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
        assertThatThrownBy(() -> ProjectArchiveZip.read(new ByteArrayInputStream(bytes("not a zip")), 1 << 20, 100))
                .isInstanceOf(ApiException.class);
    }

    /** A project with nested and empty folders, two processes, an archived one, a form and a binary file. */
    private String seededProject(String slug) {
        String project = projects.create(slug, "Loans", "Lending processes").getId();
        var tree = trees.tree(project);
        String processes = find(tree, "processes").id();
        String lending = trees.createFolder(project, processes, "lending").getId();
        trees.createFolder(project, processes, "empty");
        documents.create(project, "triage", "", apl("triage", "Triage").stripTrailing(), processes,
                "triage.apl.yaml");
        documents.create(project, "loan", "Loan approval", apl("loan", "Loan"), lending, "loan.apl.yaml");
        var old = documents.create(project, "old_one", "", apl("old_one", "Old"), processes, "old_one.apl.yaml");
        documents.archive(project, old.getId(), old.getEntityVersion(), true);
        trees.createResource(project, find(tree, "forms").id(), "approve.json", "application/json",
                ProjectResourceEntity.Kind.FORM, bytes(FORM_V1));
        trees.createResource(project, find(tree, "media").id(), "logo.bin", "application/octet-stream",
                ProjectResourceEntity.Kind.RESOURCE, new byte[] { 0, 1, 2, (byte) 0xff });
        return project;
    }

    private static Action action(ImportResult result, String path) {
        return result.entries().stream().filter(entry -> entry.path().equals(path)).findFirst().orElseThrow()
                .action();
    }

    private static void assertSameFiles(ExportedProject actual, ExportedProject expected) {
        assertThat(actual.files().keySet()).isEqualTo(expected.files().keySet());
        expected.files().forEach((path, content) ->
                assertThat(new String(actual.files().get(path), StandardCharsets.ISO_8859_1))
                        .as(path).isEqualTo(new String(content, StandardCharsets.ISO_8859_1)));
        assertThat(actual.folders()).isEqualTo(expected.folders());
    }

    private static ProjectTreeNodeDTO find(List<ProjectTreeNodeDTO> nodes, String name) {
        return nodes.stream().filter(node -> node.name().equals(name)).findFirst().orElseThrow();
    }

    private static String text(ExportedProject project, String path) {
        return new String(project.files().get(path), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private PrincipalEntity principal(String username, String subject) {
        Instant now = Instant.now();
        PrincipalEntity principal = new PrincipalEntity();
        principal.setIssuer("test");
        principal.setSubjectId(subject);
        principal.setUsername(username);
        principal.setFirstSeenAt(now);
        principal.setLastSeenAt(now);
        return principals.save(principal);
    }

    private static String apl(String key, String name) {
        return """
                version: abada.io/v1
                metadata:
                  key: %s
                  name: %s
                flow:
                  entry: start
                  nodes:
                    - id: start
                      type: webhook
                      ui: { x: 40, y: 80 }
                      next: end
                    - id: end
                      type: end
                """.formatted(key, name);
    }
}
