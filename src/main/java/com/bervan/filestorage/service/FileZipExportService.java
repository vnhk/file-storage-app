package com.bervan.filestorage.service;

import com.bervan.filestorage.model.FileDownloadException;
import com.bervan.filestorage.model.Metadata;
import com.bervan.logging.JsonLogger;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Exports accessible file metadata and disk content to a ZIP stream. */
@Service
public class FileZipExportService {
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "file-storage");
    private final FileDBStorageService database;
    private final FileDiskStorageService disk;
    private final FileDirectoryContents directoryContents;
    private final FileStorageOwnerService ownerService;

    public FileZipExportService(FileDBStorageService database, FileDiskStorageService disk,
                                FileDirectoryContents directoryContents, FileStorageOwnerService ownerService) {
        this.database = database;
        this.disk = disk;
        this.directoryContents = directoryContents;
        this.ownerService = ownerService;
    }

    public void addFilesToZip(List<UUID> ids, ZipOutputStream output) {
        for (UUID id : ids) {
            try {
                Metadata metadata = database.loadById(id).stream().findFirst()
                        .orElseThrow(() -> new FileDownloadException("Cannot get file: " + id));
                if (metadata.isDirectory()) addFolder(metadata, metadata.getFilename(), output);
                else addFile(metadata, metadata.getFilename(), output);
            } catch (Exception e) {
                log.warn("Failed to get top-level metadata or process zip entry for ID: {}", id, e);
            }
        }
    }

    private void addFolder(Metadata folder, String basePathInZip, ZipOutputStream output) throws IOException {
        String directoryEntry = basePathInZip.endsWith("/") ? basePathInZip : basePathInZip + "/";
        output.putNextEntry(new ZipEntry(directoryEntry));
        output.closeEntry();
        output.flush();

        String path = folder.getPath() != null ? folder.getPath() : "/";
        String separator = "/".equals(path) || path.endsWith("/") ? "" : "/";
        String childPath = path + separator + folder.getFilename();
        List<Metadata> children = directoryContents.load(childPath + "/", folder);
        for (Metadata child : children) {
            String entryName = directoryEntry + child.getFilename();
            try {
                if (child.isDirectory()) addFolder(child, entryName, output);
                else addFile(child, entryName, output);
            } catch (Exception e) {
                log.warn("Failed to add child to zip: {}", entryName, e);
            }
        }
    }

    private void addFile(Metadata metadata, String entryName, ZipOutputStream output) throws IOException {
        if (!ownerService.hasOwnerAccess(metadata)) {
            throw new AccessDeniedException("File is unavailable");
        }
        Path file = disk.getFile(metadata.getPath() + "/" + metadata.getFilename(),
                ownerService.rootUsername(metadata));
        if (Files.isRegularFile(file)) {
            output.putNextEntry(new ZipEntry(entryName));
            Files.copy(file, output);
            output.closeEntry();
            output.flush();
        } else {
            log.warn("File does not exist or is not a regular file on disk: {} for metadata: {}",
                    file, metadata.getFilename());
        }
    }
}
