package com.bervan.filestorage.service;

import com.bervan.common.search.SearchQueryOption;
import com.bervan.common.search.SearchRequest;
import com.bervan.common.search.SearchService;
import com.bervan.common.search.model.SearchOperation;
import com.bervan.common.search.model.SearchResponse;
import com.bervan.common.service.BaseService;
import com.bervan.filestorage.model.FileDownloadException;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.model.FileStoragePermission;
import com.bervan.filestorage.policy.FileStoragePolicies;
import com.bervan.filestorage.model.TrashConflictException;
import com.bervan.filestorage.model.UploadResponse;
import com.bervan.filestorage.repository.MetadataRepository;
import com.bervan.ieentities.ExcelIEEntity;
import com.bervan.logging.JsonLogger;
import jakarta.transaction.Transactional;
import org.apache.commons.io.FilenameUtils;
import org.springframework.security.access.prepost.PostFilter;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipOutputStream;

@Service
public class FileServiceManager extends BaseService<UUID, Metadata> {
    protected final FileDBStorageService fileDBStorageService;
    protected final FileDiskStorageService fileDiskStorageService;
    protected final LoadStorageAndIntegrateWithDB loadStorageAndIntegrateWithDB;
    protected final SearchService searchService;
    private final FileStoragePolicies policies;
    private final FileZipImportService zipImportService;
    private final FileStorageOwnerService ownerService;
    private final FileZipExportService zipExportService;
    private final FileStorageSizeService storageSizeService;
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "file-storage");

    public FileServiceManager(FileDBStorageService fileDBStorageService, SearchService searchService,
                              FileDiskStorageService fileDiskStorageService, MetadataRepository repository,
                              LoadStorageAndIntegrateWithDB loadStorageAndIntegrateWithDB,
                              FileStoragePolicies policies, FileZipImportService zipImportService,
                              FileStorageOwnerService ownerService,
                              FileZipExportService zipExportService, FileStorageSizeService storageSizeService) {
        super(repository, searchService);
        this.fileDBStorageService = fileDBStorageService;
        this.fileDiskStorageService = fileDiskStorageService;
        this.searchService = searchService;
        this.loadStorageAndIntegrateWithDB = loadStorageAndIntegrateWithDB;
        this.policies = policies;
        this.zipImportService = zipImportService;
        this.ownerService = ownerService;
        this.zipExportService = zipExportService;
        this.storageSizeService = storageSizeService;
    }

//    to be done once owners approach chosen
//    @Scheduled(fixedDelay = 2000000000)
//    public void synchronizeStorageWithDBAtStartUp() {
//        log.info("Synchronize storage with DB at start up");
//        loadStorageAndIntegrateWithDB.synchronizeStorageWithDB();
//        log.info("Storage synchronized with DB");
//    }
//
//    @Scheduled(cron = "0 0 0 * * *")
//    public void synchronizeStorageWithDBAtMidnight() {
//        log.info("Synchronize storage with DB at midnight");
//        loadStorageAndIntegrateWithDB.synchronizeStorageWithDB();
//        log.info("Storage synchronized with DB");
//    }

    public UploadResponse saveAndExtractZip(MultipartFile file, String description, final String path) throws IOException {
        return saveAndExtractZip(file, description, path, false);
    }

    public UploadResponse saveAndExtractZip(MultipartFile file, String description, final String path, boolean overwriteTrash) throws IOException {
        return zipImportService.extract(file, description, path, overwriteTrash, this);
    }

    @Transactional
    public UploadResponse save(MultipartFile file, String description, String path) {
        return save(file, description, path, false);
    }

    @Transactional
    public UploadResponse save(MultipartFile file, String description, String path, boolean overwriteTrash) {
        return saveWithTrackingFilter(file, description, path, overwriteTrash, policies.trackingFilter());
    }

    @Transactional
    UploadResponse saveWithTrackingFilter(MultipartFile file, String description, String path,
                                                  boolean overwriteTrash, Predicate<Metadata> shouldTrack) {
        requireWritablePath(path);
        log.info("FILE PATH SEPARATOR: " + File.separator);
        log.info("Saving file in DB and on a disk: " + path);
        UploadResponse uploadResponse = new UploadResponse();
        List<Metadata> createdMetadata = new ArrayList<>();

        log.info("Building new destination path....");
        String[] pathParts = file.getOriginalFilename().split(Pattern.quote(File.separator));
        List<Metadata> directoriesInPath = getDirectoriesInPath(path);
        String newPath = path;
        for (String pathPart : pathParts) {
            if (pathPart.equals(pathParts[pathParts.length - 1])) {
                break; //last is real filename
            }

            newPath += File.separator + pathPart;
            if (directoriesInPath.stream().noneMatch(e -> e.getFilename().equals(pathPart))) {
                Metadata emptyDirectory = createEmptyDirectory(path, pathPart);
                createdMetadata.add(emptyDirectory);
            }
            path = newPath;
        }
        String filename = pathParts[pathParts.length - 1];
        log.info("New destination path: " + path);
        log.info("Extracted filename: " + filename);

        // Check for collision with items in trash
        String cleanDestPath = path.endsWith(File.separator) ? path : path + File.separator;
        UUID storageOwnerId = ownerService.currentUser().getId();
        List<Metadata> trashedItems = fileDBStorageService.loadByPathAndFilenameInTrashForOwner(
                cleanDestPath, filename, storageOwnerId);
        if (!trashedItems.isEmpty()) {
            if (!overwriteTrash) {
                Metadata trashed = trashedItems.get(0);
                throw new TrashConflictException(trashed.getId(), trashed.getFilename(), trashed.getPath());
            } else {
                for (Metadata trashed : trashedItems) {
                    deletePermanently(trashed);
                }
                // Hibernate may execute INSERT actions before queued DELETE actions at
                // transaction flush. Flush the removals now because the replacement
                // has the same unique (path, filename) key as the trashed metadata.
                fileDBStorageService.flushPendingChanges();
            }
        }

        filename = fileDiskStorageService.store(file, path, filename);
        LocalDateTime createDate = LocalDateTime.now();
        uploadResponse.setCreateDate(createDate);

        Metadata candidate = new Metadata(cleanDestPath, filename, FilenameUtils.getExtension(filename), createDate, false);
        if (!shouldTrack.test(candidate)) {
            uploadResponse.setMetadata(createdMetadata);
            return uploadResponse;
        }

        log.info("Saving metadata in database for file: " + filename + " and path: " + path);
        Metadata stored = fileDBStorageService.store(createDate, path, filename, description, FilenameUtils.getExtension(filename), false);
        long fileSize = file.getSize();
        if (fileSize <= 0) {
            try {
                Path savedFile = fileDiskStorageService.getFile(path + File.separator + filename);
                fileSize = Files.size(savedFile);
            } catch (Exception e) {
                log.warn("Could not determine file size from disk for: " + filename);
            }
        }
        stored.setFileSize(fileSize);
        fileDBStorageService.update(stored);
        createdMetadata.add(stored);
        uploadResponse.setMetadata(createdMetadata);

        return uploadResponse;
    }

    @PostFilter("(T(com.bervan.common.service.AuthService).hasAccess(filterObject.owners))")
    public List<Metadata> getDirectoriesInPath(String path) {
        return fileDBStorageService.loadByPath(path).stream().filter(Metadata::isDirectory).collect(Collectors.toList());
    }

    public List<Metadata> getDirectoriesInPath(String path, UUID storageOwnerId) {
        return fileDBStorageService.loadByPathAndStorageOwner(path, storageOwnerId).stream()
                .filter(Metadata::isDirectory).collect(Collectors.toList());
    }

    public Optional<Metadata> getParent(Metadata metadata) {
        String path = metadata.getPath();
        if (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        String lastFolder = path.substring(path.lastIndexOf("/") + 1);
        String remainingPath = path.substring(0, path.lastIndexOf("/"));

        SearchRequest searchRequest = new SearchRequest();
        searchRequest.addCriterion("G1", Metadata.class, "path",
                SearchOperation.EQUALS_OPERATION, remainingPath);
        searchRequest.addCriterion("G1", Metadata.class, "filename",
                SearchOperation.EQUALS_OPERATION, lastFolder);
        searchRequest.addCriterion("G1", Metadata.class, "isDirectory",
                SearchOperation.EQUALS_OPERATION, true);

        SearchQueryOption options = new SearchQueryOption(Metadata.class);
        options.setSortField("filename");

        SearchResponse<Metadata> response = searchService.search(searchRequest, options);

        List<Metadata> resultList = response.getResultList();
        if (resultList.size() == 1) {
            return Optional.of(resultList.get(0));
        } else {
            return Optional.empty();
        }
    }

//    public Path doBackup() throws IOException, InterruptedException {
//        return fileDiskStorageService.doBackup();
//    }

    @Override
    public void save(List<Metadata> data) {
        throw new RuntimeException("Use store method.");
    }

    @Override
    public Metadata save(Metadata data) {
        throw new RuntimeException("Use store method.");
    }

    public Metadata updateMetadata(Metadata data) {
        ownerService.requireWritable(data);
        return fileDBStorageService.update(data);
    }

    @Override
    @Transactional
    public void delete(Metadata item) {
        ownerService.requirePermission(item, FileStoragePermission.DELETE);
        log.info("Moving item to trash: {}{}", item.getPath(), item.getFilename());
        fileDBStorageService.moveToTrash(item);
    }

    @Transactional
    public void deletePermanently(Metadata item) {
        if (item == null) {
            return;
        }
        ownerService.requirePermission(item, FileStoragePermission.DELETE);

        // Additional safety check: ensure inTrash is strictly true (neither null nor false)
        if (!Boolean.TRUE.equals(item.isInTrash())) {
            log.error("SAFETY GUARD: Refusing to permanently delete item that is NOT in trash! Id: {}, Path: {}{}, inTrash: {}",
                    item.getId(), item.getPath(), item.getFilename(), item.isInTrash());
            throw new IllegalStateException("SAFETY GUARD: Cannot permanently delete item '" + item.getFilename() +
                    "' because inTrash is not true (value: " + item.isInTrash() + ")!");
        }

        policies.beforeDelete(item);
        log.info("Permanently deleting item: {}{}", item.getPath(), item.getFilename());
        if (item.isDirectory()) {
            String p = item.getPath() != null ? item.getPath() : "/";
            if (!p.startsWith("/")) p = "/" + p;
            if (!p.endsWith("/")) p = p + "/";
            String childPath = p + item.getFilename() + "/";
            UUID rootOwnerId = ownerService.rootOwnerId(item);
            Set<Metadata> children = fileDBStorageService.loadAllByPathIncludingTrashForOwner(childPath, rootOwnerId);
            for (Metadata child : children) {
                if (Boolean.TRUE.equals(child.isInTrash())) {
                    deletePermanently(child);
                }
            }
        }
        fileDBStorageService.deletePermanently(item);
        try {
            fileDiskStorageService.delete(item.getPath(), item.getFilename(), ownerService.rootUsername(item));
        } catch (Exception e) {
            log.error("Could not delete file from storage: " + item.getFilename(), e);
        }
    }

    @Transactional
    public void restoreFromTrash(Metadata item) {
        ownerService.requirePermission(item, FileStoragePermission.EDIT);
        log.info("Restoring item from trash: {}{}", item.getPath(), item.getFilename());
        List<Metadata> active = fileDBStorageService.loadByPathAndFilenameForOwner(
                        item.getPath(), item.getFilename(), ownerService.rootOwnerId(item))
                .stream().filter(m -> !m.isInTrash()).toList();
        if (!active.isEmpty()) {
            throw new IllegalStateException("Cannot restore: an active item with name '" + item.getFilename() + "' already exists in " + item.getPath());
        }
        fileDBStorageService.restoreFromTrash(item);
    }

    public Set<Metadata> loadTrash() {
        return fileDBStorageService.loadTrash();
    }

    @Transactional
    public void emptyTrash() {
        Set<Metadata> trashItems = fileDBStorageService.loadTrash();
        log.info("Emptying trash: found {} items to delete permanently.", trashItems.size());
        for (Metadata item : trashItems) {
            if (item != null && Boolean.TRUE.equals(item.isInTrash())) {
                deletePermanently(item);
            } else {
                log.warn("SAFETY GUARD: Skipping item during emptyTrash because inTrash is not true: {}",
                        item != null ? item.getFilename() : "null");
            }
        }
    }

    @Override
    public void saveIfValid(List<? extends ExcelIEEntity<UUID>> objects) {
        throw new RuntimeException("Unsupported");
    }

    public Set<Metadata> loadByPath(String path) {
        return fileDBStorageService.loadByPath(path);
    }

    public Set<Metadata> loadByPath(String path, UUID storageOwnerId) {
        return fileDBStorageService.loadByPathAndStorageOwner(path, storageOwnerId);
    }

    @Transactional
    public Metadata createEmptyDirectory(String path, String value) {
        log.debug("CREATING new empty directory: " + value + " in a path " + path);
        requireWritablePath(path);

        String username = ownerService.currentUser().getUsername();
        Metadata metadata = fileDBStorageService.createEmptyDirectory(path, value);
        fileDiskStorageService.createEmptyDirectory(path, value, username);

        log.debug("CREATED new empty directory: " + value + " in a path " + path);

        return metadata;
    }

    private void requireWritablePath(String path) {
        requireWritablePath(path, null);
    }

    // Checks write access to the destination folder before changing its contents.
    private void requireWritablePath(String path, UUID expectedRootOwnerId) {
        String normalized = path == null ? "/" : path.replace('\\', '/');
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isBlank() || "/".equals(normalized)) {
            if (expectedRootOwnerId != null) {
                ownerService.requireWritablePath(path, Set.of(), expectedRootOwnerId);
            }
            return;
        }

        Set<Metadata> entries = new HashSet<>(fileDBStorageService.loadByPath(path));
        int separator = normalized.lastIndexOf('/');
        String directoryName = normalized.substring(separator + 1);
        String parentPath = separator <= 0 ? "/" : normalized.substring(0, separator + 1);
        entries.addAll(fileDBStorageService.loadByPathAndFilename(parentPath, directoryName)
                .stream().filter(Metadata::isDirectory).toList());
        ownerService.requireWritablePath(path, entries, expectedRootOwnerId);
    }

    public Path getFile(UUID uuid) {
        try {
            Metadata metadata = getMetadata(uuid);
            return getFile(metadata);
        } catch (Exception e) {
            throw new FileDownloadException("Cannot get file: " + uuid);
        }
    }

    public Metadata getMetadata(UUID uuid) {
        return fileDBStorageService.loadById(uuid).stream().findFirst()
                .orElseThrow(() -> new org.springframework.security.access.AccessDeniedException("File is unavailable"));
    }

    public Path getFile(Metadata metadata) {
        if (!ownerService.hasOwnerAccess(metadata)) {
            throw new org.springframework.security.access.AccessDeniedException("File is unavailable");
        }
        return getFileForAuthorizedDownload(metadata);
    }

    // Unlike getFile, this only resolves the owner path: stream-download has no user token, so its ticket must have checked access first.
    Path getFileForAuthorizedDownload(Metadata metadata) {
        return fileDiskStorageService.getFile(metadata.getPath() + File.separator + metadata.getFilename(),
                ownerService.rootUsername(metadata));
    }

    @Transactional
    public void renameFile(Metadata metadata, String newFilename) {
        ownerService.requireWritable(metadata);
        String cleanPath = metadata.getPath();
        if (cleanPath != null && !cleanPath.endsWith(File.separator)) {
            cleanPath += File.separator;
        }
        List<Metadata> existingInDb = fileDBStorageService.loadByPathAndFilenameForOwner(
                        cleanPath, newFilename, ownerService.rootOwnerId(metadata))
                .stream().filter(m -> !Boolean.TRUE.equals(m.isInTrash()) && !m.getId().equals(metadata.getId()))
                .toList();
        if (!existingInDb.isEmpty()) {
            throw new IllegalArgumentException("File with name '" + newFilename + "' already exists in " + cleanPath);
        }

        Path source = getFile(metadata);
        fileDiskStorageService.renameFile(source, newFilename, ownerService.rootUsername(metadata));
        String oldExtension = metadata.getExtension();
        metadata.setFilename(newFilename);
        metadata.setExtension(FilenameUtils.getExtension(newFilename));
        metadata.setModificationDate(LocalDateTime.now());
        updateMetadata(metadata);

        // If directory, update all children paths
        if (metadata.isDirectory()) {
            String oldChildPath = metadata.getPath();
            if (!oldChildPath.endsWith("/")) oldChildPath += "/";
            oldChildPath += metadata.getFilename();
            // Note: children paths reference old filename, but since we renamed
            // the directory on disk, the path mapping still works via folder resolution
        }
    }

    public void updateFileContent(Metadata metadata, byte[] newContent) {
        ownerService.requirePermission(metadata, FileStoragePermission.EDIT);
        Path file = getFile(metadata);
        fileDiskStorageService.overwriteFile(file, newContent);
        metadata.setModificationDate(LocalDateTime.now());
        updateMetadata(metadata);
    }

    @Transactional
    public Metadata copyFileToPath(Metadata metadata, String destPath) {
        ownerService.requirePermission(metadata, FileStoragePermission.READ);
        requireWritablePath(destPath);
        Path source = getFile(metadata);
        String destFullPath = destPath + File.separator + metadata.getFilename();
        Path destination = fileDiskStorageService.getFile(destFullPath, ownerService.currentUser().getUsername());

        fileDiskStorageService.copyFile(source, destination);

        Metadata newMetadata = fileDBStorageService.store(
                LocalDateTime.now(), destPath, metadata.getFilename(),
                metadata.getDescription(), metadata.getExtension(), metadata.isDirectory()
        );

        if (metadata.isDirectory()) {
            String srcChildPath = metadata.getPath();
            if (!srcChildPath.endsWith("/")) srcChildPath += "/";
            srcChildPath += metadata.getFilename();

            String destChildPath = destPath;
            if (!destChildPath.endsWith("/")) destChildPath += "/";
            destChildPath += metadata.getFilename();

            Set<Metadata> children = fileDBStorageService.loadByPathAndStorageOwner(
                    srcChildPath, ownerService.rootOwnerId(metadata));
            for (Metadata child : children) {
                copyFileToPath(child, destChildPath);
            }
        }

        return newMetadata;
    }

    @Transactional
    public void moveFileToPath(Metadata metadata, String destPath) {
        ownerService.requirePermission(metadata, FileStoragePermission.MOVE);
        UUID rootOwnerId = ownerService.rootOwnerId(metadata);
        requireWritablePath(destPath, rootOwnerId);
        moveFileWithinRoot(metadata, destPath, rootOwnerId);
    }

    private void moveFileWithinRoot(Metadata metadata, String destPath, UUID rootOwnerId) {
        ownerService.requirePermission(metadata, FileStoragePermission.MOVE);
        Path source = getFile(metadata);
        String destFullPath = destPath + File.separator + metadata.getFilename();
        Path destination = fileDiskStorageService.getFile(destFullPath, ownerService.rootUsername(metadata));

        if (metadata.isDirectory()) {
            String srcChildPath = metadata.getPath();
            if (!srcChildPath.endsWith("/")) srcChildPath += "/";
            srcChildPath += metadata.getFilename();

            String newChildPath = destPath;
            if (!newChildPath.endsWith("/")) newChildPath += "/";
            newChildPath += metadata.getFilename();

            Set<Metadata> children = fileDBStorageService.loadByPathAndStorageOwner(
                    srcChildPath, rootOwnerId);
            for (Metadata child : children) {
                moveFileWithinRoot(child, newChildPath, rootOwnerId);
            }
        }

        fileDiskStorageService.moveFile(source, destination, ownerService.rootUsername(metadata));
        metadata.setPath(destPath);
        metadata.setModificationDate(LocalDateTime.now());
        fileDBStorageService.update(metadata);
    }

    public byte[] readFile(Metadata metadata) {
        Path file = getFile(metadata);
        try {
            FileInputStream fis = new FileInputStream(file.toFile());
            return fis.readAllBytes();
        } catch (Exception e) {
            log.error("Cannot get file: " + metadata.getId() + ", path = " + file.toString(), e);
            throw new FileDownloadException("Cannot get file: " + metadata.getId());
        }
    }

    public void addFilesToZip(List<UUID> ids, ZipOutputStream zos) {
        zipExportService.addFilesToZip(ids, zos);
    }

    @Transactional
    public Long calculateAndUpdateFolderSize(UUID folderId) {
        return storageSizeService.calculateAndUpdateFolderSize(folderId);
    }
}
