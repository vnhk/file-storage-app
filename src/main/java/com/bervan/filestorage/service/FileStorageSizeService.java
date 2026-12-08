package com.bervan.filestorage.service;

import com.bervan.filestorage.model.Metadata;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Calculates folder sizes using the selected owner's root and visible metadata. */
@Service
public class FileStorageSizeService {
    private final FileDBStorageService database;
    private final FileDiskStorageService disk;
    private final FileDirectoryContents directoryContents;
    private final FileStorageOwnerService ownerService;

    public FileStorageSizeService(FileDBStorageService database, FileDiskStorageService disk,
                                  FileDirectoryContents directoryContents, FileStorageOwnerService ownerService) {
        this.database = database;
        this.disk = disk;
        this.directoryContents = directoryContents;
        this.ownerService = ownerService;
    }

    @Transactional
    public Long calculateAndUpdateFolderSize(UUID folderId) {
        Metadata folder = database.loadById(folderId).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Folder not found: " + folderId));
        ownerService.requirePermission(folder, com.bervan.filestorage.model.FileStoragePermission.READ);
        if (!folder.isDirectory()) return folder.getFileSize() != null ? folder.getFileSize() : 0L;
        long totalSize = calculateDirectorySizeRecursive(folder);
        folder.setFileSize(totalSize);
        database.update(folder);
        return totalSize;
    }

    private long calculateDirectorySizeRecursive(Metadata folder) {
        String path = folder.getPath() != null ? folder.getPath() : "/";
        String separator = "/".equals(path) || path.endsWith("/") ? "" : "/";
        String childPath = path + separator + folder.getFilename() + "/";
        List<Metadata> children;
        try {
            children = directoryContents.load(childPath, folder);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Cannot calculate directory size: " + childPath, e);
        }

        long total = 0L;
        for (Metadata child : children) {
            ownerService.requirePermission(child, com.bervan.filestorage.model.FileStoragePermission.READ);
            if (child.isDirectory()) {
                long subdirectorySize = calculateDirectorySizeRecursive(child);
                child.setFileSize(subdirectorySize);
                database.update(child);
                total += subdirectorySize;
                continue;
            }

            long fileSize = child.getFileSize() != null && child.getFileSize() > 0 ? child.getFileSize() : 0L;
            if (fileSize == 0L) {
                Path file = disk.getFile(child.getPath() + "/" + child.getFilename(),
                        ownerService.rootUsername(child));
                if (Files.isRegularFile(file)) {
                    try {
                        fileSize = Files.size(file);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException("Cannot read file size: " + file, e);
                    }
                    child.setFileSize(fileSize);
                    if (child.getId() != null) database.update(child);
                }
            }
            total += fileSize;
        }
        return total;
    }
}
