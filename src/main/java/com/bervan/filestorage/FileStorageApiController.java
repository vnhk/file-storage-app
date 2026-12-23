package com.bervan.filestorage;

import com.bervan.filestorage.dto.MoveFilesRequest;
import com.bervan.filestorage.dto.FileStoragePermissionRequest;
import com.bervan.filestorage.dto.FileStoragePermissionDto;
import com.bervan.filestorage.dto.TrashConflictResponse;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.policy.FileStoragePolicies;
import com.bervan.filestorage.model.TrashConflictException;
import com.bervan.filestorage.model.TrashZipConflictException;
import com.bervan.filestorage.service.FileEncryptionService;
import com.bervan.filestorage.service.FileServiceManager;
import com.bervan.filestorage.service.FileStorageApiHelper;
import com.bervan.filestorage.service.FileStorageSharingService;
import com.bervan.filestorage.service.LoadStorageAndIntegrateWithDB;
import com.bervan.logging.JsonLogger;
import jakarta.annotation.security.PermitAll;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.core.io.UrlResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.Deflater;
import java.util.zip.ZipOutputStream;

@RestController
@RequestMapping("/api/files")
public class FileStorageApiController {

    private static final int DEFAULT_ZIP_BUFFER_SIZE = 64 * 1024; // 64 KB buffer
    private static final String APPLICATION_ZIP_VALUE = "application/zip";
    private static final String BYTES_UNIT = "bytes";

    private final JsonLogger log = JsonLogger.getLogger(getClass(), "file-storage");
    private final FileServiceManager fileServiceManager;
    private final FileStoragePolicies policies;
    private final FileEncryptionService fileEncryptionService;
    private final LoadStorageAndIntegrateWithDB loadStorageAndIntegrateWithDB;
    private final FileStorageApiHelper fileStorageApiHelper;
    private final FileStorageSharingService sharingService;

    public FileStorageApiController(FileServiceManager fileServiceManager,
                                    FileEncryptionService fileEncryptionService,
                                    LoadStorageAndIntegrateWithDB loadStorageAndIntegrateWithDB,
                                    FileStorageApiHelper fileStorageApiHelper, FileStoragePolicies policies,
                                    FileStorageSharingService sharingService) {
        this.fileServiceManager = fileServiceManager;
        this.fileEncryptionService = fileEncryptionService;
        this.loadStorageAndIntegrateWithDB = loadStorageAndIntegrateWithDB;
        this.fileStorageApiHelper = fileStorageApiHelper;
        this.policies = policies;
        this.sharingService = sharingService;
    }

    @PostMapping("/{id}/shares/{username}")
    public ResponseEntity<Void> grantReadOnlyAccess(@PathVariable UUID id, @PathVariable String username) {
        sharingService.grantReadOnly(fileServiceManager.getMetadata(id), username);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}/shares/{username}")
    public ResponseEntity<Void> revokeReadOnlyAccess(@PathVariable UUID id, @PathVariable String username) {
        sharingService.revokeReadOnly(fileServiceManager.getMetadata(id), username);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{id}/permissions/{username}")
    public ResponseEntity<Void> setPermissions(@PathVariable UUID id, @PathVariable String username,
                                               @RequestBody FileStoragePermissionRequest permissions) {
        sharingService.grant(fileServiceManager.getMetadata(id), username, permissions);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/permissions")
    public ResponseEntity<List<FileStoragePermissionDto>> listPermissions(@PathVariable UUID id) {
        return ResponseEntity.ok(sharingService.list(fileServiceManager.getMetadata(id)));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Void> handleAccessDenied() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @GetMapping
    public ResponseEntity<List<MetadataDto>> list(@RequestParam(defaultValue = "/") String path,
                                                  @RequestParam(required = false) UUID storageOwnerId) {
        Set<Metadata> items = storageOwnerId == null
                ? fileServiceManager.loadByPath(path)
                : fileServiceManager.loadByPath(path, storageOwnerId);
        List<MetadataDto> result = items.stream()
                .sorted(Comparator.comparing(Metadata::isDirectory).reversed()
                        .thenComparing(m -> m.getFilename().toLowerCase()))
                .map(MetadataDto::from)
                .collect(Collectors.toList());
        return ResponseEntity.ok(result);
    }

    @GetMapping("/untracked-extensions")
    public List<String> untrackedExtensions(@RequestParam(defaultValue = "/") String path) {
        return policies.untrackedExtensions(path);
    }

    private ResponseEntity.BodyBuilder counted(String operation, HttpStatus status, int completed, int total) {
        log.info("File operation={} completed={}/{} status={}", operation, completed, total, status.value());
        return ResponseEntity.status(status)
                .header("X-Completed-Count", Integer.toString(completed))
                .header("X-Requested-Count", Integer.toString(total));
    }

    @PostMapping("/upload")
    public ResponseEntity<?> upload(
            @RequestParam(defaultValue = "/") String path,
            @RequestParam(defaultValue = "") String description,
            @RequestParam(defaultValue = "false") boolean extract,
            @RequestParam(defaultValue = "false") boolean overwriteTrash,
            @RequestParam("files") List<MultipartFile> files
    ) {
        int completed = 0;
        List<MetadataDto> saved = new ArrayList<>();
        for (MultipartFile file : files) {
            try {
                String name = file.getOriginalFilename() != null ? file.getOriginalFilename() : "";
                if (extract && name.toLowerCase().endsWith(".zip")) {
                    var response = fileServiceManager.saveAndExtractZip(file, description, path, overwriteTrash);
                    response.getMetadata().forEach(m -> saved.add(MetadataDto.from(m)));
                } else {
                    var response = fileServiceManager.save(file, description, path, overwriteTrash);
                    response.getMetadata().forEach(m -> saved.add(MetadataDto.from(m)));
                }
                completed++;
            } catch (TrashConflictException e) {
                TrashConflictResponse response = TrashConflictResponse.ofSingleConflict(
                        e.getMetadataId().toString(),
                        e.getFilename(),
                        e.getPath(),
                        e.getMessage()
                );
                return counted("upload", HttpStatus.CONFLICT, completed, files.size()).body(response);
            } catch (TrashZipConflictException e) {
                TrashConflictResponse response = TrashConflictResponse.ofZipConflict(
                        e.getConflicts(),
                        e.getMessage()
                );
                return counted("upload", HttpStatus.CONFLICT, completed, files.size()).body(response);
            } catch (AccessDeniedException e) {
                return counted("upload", HttpStatus.FORBIDDEN, completed, files.size()).build();
            } catch (Exception e) {
                log.error("Failed to upload file", e);
                return counted("upload", HttpStatus.INTERNAL_SERVER_ERROR, completed, files.size()).build();
            }
        }
        return counted("upload", HttpStatus.OK, completed, files.size()).body(saved);
    }

    @GetMapping("/trash")
    public ResponseEntity<List<MetadataDto>> listTrash() {
        Set<Metadata> items = fileServiceManager.loadTrash();
        List<MetadataDto> result = items.stream()
                .sorted(Comparator.comparing(Metadata::getInTrashStartDate, Comparator.nullsLast(Comparator.reverseOrder())))
                .map(MetadataDto::from)
                .collect(Collectors.toList());
        return ResponseEntity.ok(result);
    }

    @PostMapping("/trash/restore")
    public ResponseEntity<Void> restoreFromTrash(@RequestBody List<UUID> ids) {
        int completed = 0;
        try {
            for (UUID id : ids) {
                Metadata m = fileServiceManager.getMetadata(id);
                if (m != null) {
                    fileServiceManager.restoreFromTrash(m);
                    completed++;
                }
            }
            return counted("restore", HttpStatus.OK, completed, ids.size()).build();
        } catch (IllegalStateException e) {
            return counted("restore", HttpStatus.CONFLICT, completed, ids.size()).build();
        } catch (AccessDeniedException e) {
            return counted("restore", HttpStatus.FORBIDDEN, completed, ids.size()).build();
        } catch (Exception e) {
            log.error("Failed to restore items from trash", e);
            return counted("restore", HttpStatus.INTERNAL_SERVER_ERROR, completed, ids.size()).build();
        }
    }

    @PostMapping("/trash/permanent")
    public ResponseEntity<Void> deletePermanently(@RequestBody List<UUID> ids) {
        int completed = 0;
        try {
            for (UUID id : ids) {
                Metadata m = fileServiceManager.getMetadata(id);
                if (m != null) {
                    if (!Boolean.TRUE.equals(m.isInTrash())) {
                        log.error("SAFETY GUARD: Rejecting permanent deletion of item not in trash: {}", id);
                        return counted("permanent-delete", HttpStatus.BAD_REQUEST, completed, ids.size()).build();
                    }
                    fileServiceManager.deletePermanently(m);
                    completed++;
                }
            }
            return counted("permanent-delete", HttpStatus.OK, completed, ids.size()).build();
        } catch (IllegalStateException e) {
            log.error("Safety guard triggered: " + e.getMessage());
            return counted("permanent-delete", HttpStatus.BAD_REQUEST, completed, ids.size()).build();
        } catch (AccessDeniedException e) {
            return counted("permanent-delete", HttpStatus.FORBIDDEN, completed, ids.size()).build();
        } catch (Exception e) {
            log.error("Failed to permanently delete items", e);
            return counted("permanent-delete", HttpStatus.INTERNAL_SERVER_ERROR, completed, ids.size()).build();
        }
    }

    @DeleteMapping("/trash/empty")
    public ResponseEntity<Void> emptyTrash() {
        try {
            var result = fileServiceManager.emptyTrash();
            return counted("empty-trash", HttpStatus.OK, result.deleted(), result.requested()).build();
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (Exception e) {
            log.error("Failed to empty trash", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @PostMapping("/folder")
    public ResponseEntity<MetadataDto> createFolder(
            @RequestParam(defaultValue = "/") String path,
            @RequestParam String name
    ) {
        try {
            Metadata dir = fileServiceManager.createEmptyDirectory(path, name);
            return ResponseEntity.ok(MetadataDto.from(dir));
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (Exception e) {
            log.error("Failed to create folder", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    public record TrashResult(List<UUID> failedIds) {}

    @PostMapping("/trash")
    public ResponseEntity<TrashResult> moveToTrash(@RequestBody List<UUID> ids) {
        if (ids.isEmpty() || ids.stream().anyMatch(id -> id == null)) {
            return ResponseEntity.badRequest().build();
        }
        // Each item uses the same permission check and transaction as a single deletion.
        List<UUID> failed = new ArrayList<>();
        List<UUID> distinct = ids.stream().distinct().toList();
        for (UUID id : distinct) {
            if (!trashItem(id).is2xxSuccessful()) failed.add(id);
        }
        return counted("trash", HttpStatus.OK, distinct.size() - failed.size(), distinct.size())
                .body(new TrashResult(failed));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        HttpStatus status = trashItem(id);
        return counted("trash", status, status.is2xxSuccessful() ? 1 : 0, 1).build();
    }

    private HttpStatus trashItem(UUID id) {
        try {
            Metadata item = fileServiceManager.getMetadata(id);
            if (item == null) return HttpStatus.NOT_FOUND;
            fileServiceManager.delete(item);
            return HttpStatus.OK;
        } catch (AccessDeniedException e) {
            return HttpStatus.FORBIDDEN;
        } catch (Exception e) {
            log.error("Failed to delete item: " + id, e);
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
    }

    @PatchMapping("/{id}/rename")
    public ResponseEntity<Void> rename(@PathVariable UUID id, @RequestParam String name) {
        try {
            Metadata m = fileServiceManager.getMetadata(id);
            fileServiceManager.renameFile(m, name);
            return ResponseEntity.ok().build();
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (Exception e) {
            log.error("Failed to rename item: " + id, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @PostMapping("/move")
    public ResponseEntity<Void> moveAll(@RequestBody MoveFilesRequest request,
                                        @RequestParam(required = false) String destPath) {
        int completed = 0;
        int requested = request.getIds() == null ? 0 : request.getIds().size();
        try {
            String targetPath = destPath != null && !destPath.isBlank() ? destPath : request.getDestPath();
            if (targetPath == null || request.getIds() == null) {
                return ResponseEntity.badRequest().build();
            }
            for (UUID id : request.getIds()) {
                Metadata m = fileServiceManager.getMetadata(id);
                if (m != null) {
                    fileServiceManager.moveFileToPath(m, targetPath);
                    completed++;
                }
            }
            return counted("move", HttpStatus.OK, completed, requested).build();
        } catch (AccessDeniedException e) {
            return counted("move", HttpStatus.FORBIDDEN, completed, requested).build();
        } catch (Exception e) {
            log.error("Failed to move items", e);
            return counted("move", HttpStatus.INTERNAL_SERVER_ERROR, completed, requested).build();
        }
    }

    @GetMapping("/directories")
    public ResponseEntity<List<MetadataDto>> listDirectories(@RequestParam(defaultValue = "/") String path,
                                                               @RequestParam(required = false) UUID storageOwnerId) {
        List<Metadata> dirs = storageOwnerId == null
                ? fileServiceManager.getDirectoriesInPath(path)
                : fileServiceManager.getDirectoriesInPath(path, storageOwnerId);
        return ResponseEntity.ok(dirs.stream().map(MetadataDto::from).collect(Collectors.toList()));
    }

    @PostMapping("/{id}/calculate-size")
    public ResponseEntity<Long> calculateFolderSize(@PathVariable UUID id) {
        try {
            Long totalSize = fileServiceManager.calculateAndUpdateFolderSize(id);
            return ResponseEntity.ok(totalSize);
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (Exception e) {
            log.error("Failed to calculate folder size for: " + id, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @PostMapping("/{id}/unlock")
    public ResponseEntity<Void> unlockFile(@PathVariable UUID id,
                                           @RequestParam String password,
                                           HttpSession session) {
        try {
            Metadata m = fileServiceManager.getMetadata(id);
            if (!m.isEncrypted()) return ResponseEntity.badRequest().build();
            byte[] key = fileEncryptionService.deriveKey(password, m.getEncryptionSalt());
            boolean valid = fileEncryptionService.verifyPassword(key, m.getEncryptionIv(), m.getEncryptionVerifier());
            if (!valid) return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            fileStorageApiHelper.saveEncryptionKeysToSession(session, id, key, m.getEncryptionIv());
            return ResponseEntity.ok().build();
        } catch (Exception e) {
            log.error("Failed to unlock file: " + id, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @PutMapping("/{id}/content")
    public ResponseEntity<Void> updateContent(@PathVariable UUID id, @RequestBody String content) {
        try {
            Metadata m = fileServiceManager.getMetadata(id);
            fileServiceManager.updateFileContent(m, content.getBytes(StandardCharsets.UTF_8));
            return ResponseEntity.ok().build();
        } catch (AccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (Exception e) {
            log.error("Failed to update file content: " + id, e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @PostMapping("/sync")
    public ResponseEntity<Void> sync(@RequestParam(defaultValue = "/") String path) {
        try {
            loadStorageAndIntegrateWithDB.synchronizeStorageWithDB(path);
            return ResponseEntity.ok().build();
        } catch (Exception e) {
            log.error("Failed to synchronize storage with DB", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @PostMapping("/download-zip")
    public void downloadZip(@RequestBody List<UUID> ids, HttpServletResponse response) throws IOException {
        response.setContentType(APPLICATION_ZIP_VALUE);
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"files.zip\"");
        try (BufferedOutputStream bos = new BufferedOutputStream(response.getOutputStream(), DEFAULT_ZIP_BUFFER_SIZE);
             ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.setLevel(Deflater.BEST_SPEED);
            fileServiceManager.addFilesToZip(ids, zos);
            zos.flush();
        }
    }

    @GetMapping("/thumbnail")
    public ResponseEntity<byte[]> getThumbnail(
            @RequestParam UUID uuid,
            @RequestParam(required = false, defaultValue = "true") boolean scale,
            @RequestParam(required = false) Double maxSize,
            HttpSession session) throws IOException {
        return fileStorageApiHelper.getThumbnail(uuid, scale, maxSize, session);
    }

    @PostMapping("/create-stream-download")
    public ResponseEntity<UUID> createStreamDownload(@RequestParam UUID metadataUuid) {
        return fileStorageApiHelper.createStreamDownload(metadataUuid);
    }

    @GetMapping("/stream-download")
    @PermitAll
    public ResponseEntity<StreamingResponseBody> streamDownload(
            @RequestParam UUID downloadItemUuid,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader)
            throws IOException {
        return fileStorageApiHelper.streamDownload(downloadItemUuid, rangeHeader);
    }

    @GetMapping("/download")
    public ResponseEntity<UrlResource> downloadFile(@RequestParam UUID uuid, HttpServletResponse response) throws IOException {
        response.addHeader(HttpHeaders.ACCEPT_RANGES, BYTES_UNIT);
        Path file = fileServiceManager.getFile(uuid);
        UrlResource urlResource = new UrlResource(file.toUri());

        String[] pathParts = file.getFileName().toString().split(File.separator);
        String filename = pathParts[pathParts.length - 1];

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .body(urlResource);
    }
}
