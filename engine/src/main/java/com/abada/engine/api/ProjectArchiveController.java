package com.abada.engine.api;

import com.abada.engine.project.ProjectArchiveService;
import com.abada.engine.project.ProjectArchiveZip;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Git sync step G1: a project as a ZIP of its folder (processes as
 * {@code *.apl.yaml}, forms, resources, {@code abada.project.yaml}), and the
 * import of such a folder. Opt-in: nothing changes for a project that never
 * calls these endpoints.
 */
@RestController
@RequestMapping("/v1/projects/{projectId}")
public class ProjectArchiveController {
    public static final String ZIP = "application/zip";

    private final ProjectArchiveService archives;
    private final long maxBytes;
    private final int maxEntries;

    public ProjectArchiveController(ProjectArchiveService archives,
            @Value("${abada.project-import.max-bytes:67108864}") long maxBytes,
            @Value("${abada.project-import.max-entries:10000}") int maxEntries) {
        this.archives = archives;
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
    }

    @GetMapping(value = "/export", produces = ZIP)
    public ResponseEntity<byte[]> export(@PathVariable String projectId,
            @RequestParam(defaultValue = "false") boolean includeArchived) {
        ProjectArchiveService.ExportedProject project = archives.export(projectId, includeArchived);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(ZIP))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(project.slug() + ".zip").build().toString())
                .body(ProjectArchiveZip.write(project));
    }

    /**
     * Imports a ZIP sent as the raw request body ({@code application/zip} or
     * {@code application/octet-stream}). {@code dryRun=true} reports what would
     * change without writing. A conflict answers {@code 409} and writes nothing.
     */
    @PostMapping(value = "/import", consumes = { ZIP, MediaType.APPLICATION_OCTET_STREAM_VALUE })
    public ResponseEntity<ProjectArchiveService.ImportResult> importArchive(@PathVariable String projectId,
            @RequestParam(defaultValue = "false") boolean dryRun, HttpServletRequest request) throws IOException {
        ProjectArchiveZip.Contents contents = ProjectArchiveZip.read(request.getInputStream(), maxBytes, maxEntries);
        return ResponseEntity.ok(archives.importFiles(projectId, contents.files(), contents.folders(), dryRun));
    }
}
