package com.abada.engine.project;

import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.springframework.http.HttpStatus;

/**
 * The ZIP form of an exported project folder. Writing is deterministic:
 * entries in path order, one fixed timestamp, no extra fields, so the same
 * project gives the same archive. Reading is bounded against oversized and
 * decompression-bomb archives and rejects unsafe paths.
 */
public final class ProjectArchiveZip {
    /** DOS time cannot go below 1980; a fixed value keeps archives reproducible. */
    private static final LocalDateTime FIXED_TIME = LocalDateTime.of(1980, 1, 1, 0, 0);

    public record Contents(Map<String, byte[]> files, SortedSet<String> folders) {}

    private ProjectArchiveZip() {}

    public static byte[] write(ProjectArchiveService.ExportedProject project) {
        SortedSet<String> directories = new TreeSet<>(ProjectTreeService.SYSTEM_ROOT_FOLDER_NAMES);
        directories.addAll(project.folders());
        for (String path : project.files().keySet()) {
            for (int slash = path.indexOf('/'); slash > 0; slash = path.indexOf('/', slash + 1)) {
                directories.add(path.substring(0, slash));
            }
        }
        SortedMap<String, byte[]> entries = new TreeMap<>();
        for (String directory : directories) entries.put(directory + "/", null);
        entries.putAll(project.files());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                ZipEntry zipEntry = new ZipEntry(entry.getKey());
                zipEntry.setTimeLocal(FIXED_TIME);
                zip.putNextEntry(zipEntry);
                if (entry.getValue() != null) zip.write(entry.getValue());
                zip.closeEntry();
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return out.toByteArray();
    }

    /**
     * Reads an archive into files and folders. When the manifest is not at the
     * top but every entry sits in one top folder that holds it (a repository
     * zipped with its folder), that folder is stripped.
     */
    public static Contents read(InputStream input, long maxTotalBytes, int maxEntries) {
        Map<String, byte[]> files = new TreeMap<>();
        SortedSet<String> folders = new TreeSet<>();
        long total = 0;
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            byte[] buffer = new byte[8192];
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > maxEntries) throw tooLarge("more than " + maxEntries + " entries");
                String name = entry.getName();
                if (entry.isDirectory()) {
                    folders.add(ProjectArchiveService.normalizePath(name));
                    continue;
                }
                String path = ProjectArchiveService.normalizePath(name);
                ByteArrayOutputStream content = new ByteArrayOutputStream();
                int read;
                while ((read = zip.read(buffer)) > 0) {
                    total += read;
                    if (total > maxTotalBytes) throw tooLarge("more than " + maxTotalBytes + " bytes once unpacked");
                    content.write(buffer, 0, read);
                }
                if (files.put(path, content.toByteArray()) != null) {
                    throw invalid("The archive holds '" + path + "' twice");
                }
            }
        } catch (IOException exception) {
            throw invalid("The upload is not a readable ZIP archive");
        }
        if (files.isEmpty() && folders.isEmpty()) throw invalid("The archive is empty or not a ZIP file");
        return stripTopFolder(new Contents(files, folders));
    }

    private static Contents stripTopFolder(Contents contents) {
        if (contents.files().containsKey(ProjectArchiveService.MANIFEST)) return contents;
        String top = null;
        for (String path : contents.files().keySet()) {
            int slash = path.indexOf('/');
            if (slash < 0) return contents;
            String first = path.substring(0, slash);
            if (top == null) top = first;
            else if (!top.equals(first)) return contents;
        }
        if (top == null || !contents.files().containsKey(top + "/" + ProjectArchiveService.MANIFEST)) {
            return contents;
        }
        String prefix = top + "/";
        Map<String, byte[]> files = new TreeMap<>();
        contents.files().forEach((path, bytes) -> files.put(path.substring(prefix.length()), bytes));
        SortedSet<String> folders = new TreeSet<>();
        for (String folder : contents.folders()) {
            if (folder.startsWith(prefix)) folders.add(folder.substring(prefix.length()));
        }
        return new Contents(files, folders);
    }

    private static ApiException tooLarge(String what) {
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, ApiErrorCode.INVALID_REQUEST,
                "The project archive is too large: " + what);
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST, message);
    }
}
