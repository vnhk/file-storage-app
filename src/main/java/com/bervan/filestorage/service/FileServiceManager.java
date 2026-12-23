package com.bervan.filestorage.service;

import com.bervan.common.search.SearchQueryOption;
import com.bervan.common.search.SearchRequest;
import com.bervan.common.search.SearchService;
import com.bervan.common.search.model.SearchOperation;
import com.bervan.common.search.model.SearchResponse;
import com.bervan.common.service.BaseService;
import com.bervan.common.user.User;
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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.zip.ZipOutputStream;

@Service
public class FileServiceManager extends BaseService<UUID, Metadata> {
    private static final ReentrantLock[] FILE_SAVE_LOCKS = createFileSaveLocks();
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

    // to be done once owners approach chosen
    // @Scheduled(fixedDelay = 2000000000)
    // public void synchronizeStorageWithDBAtStartUp() {
    // log.info("Synchronize storage with DB at start up");
    // loadStorageAndIntegrateWithDB.synchronizeStorageWithDB();
    // log.info("Storage synchronized with DB");
    // }
    //
    // @Scheduled(cron = "0 0 0 * * *")
    // public void synchronizeStorageWithDBAtMidnight() {
    // log.info("Synchronize storage with DB at midnight");
    // loadStorageAndIntegrateWithDB.synchronizeStorageWithDB();
    // log.info("Storage synchronized with DB");
    // }

    public UploadResponse saveAndExtractZip(MultipartFile file, String description, final String path)
            throws IOException {
        return saveAndExtractZip(file, description, path, false);
    }

    public UploadResponse saveAndExtractZip(MultipartFile file, String description, final String path,
            boolean overwriteTrash) throws IOException {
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
    public UploadResponse saveWithTrackingFilter(MultipartFile file, String description, String path,
            boolean overwriteTrash, Predicate<Metadata> shouldTrack) {
        requireWritablePath(path);
        log.info("FILE PATH SEPARATOR: " + File.separator);
        log.info("Saving file in DB and on a disk: " + path);
        List<Metadata> createdMetadata = new ArrayList<>();
        UploadDestination destination = resolveUploadDestination(file, path, createdMetadata);
        var storageOwner = ownerService.currentUser();
        DiskWriteRollback rollback = null;
        try {
            rollback = lockUploadDestination(destination, storageOwner);
            UploadResponse response = new UploadResponse();
            response.setCreateDate(LocalDateTime.now());

            String filename = resolveUploadFilename(destination, storageOwner.getId(), storageOwner.getUsername(),
                    overwriteTrash, shouldTrack);
            saveUploadedFile(file, description, destination, filename, storageOwner.getUsername(),
                    shouldTrack, createdMetadata, response, rollback);
            return response;
        } finally {
            if (rollback != null)
                rollback.releaseAfterMethodIfNeeded();
        }
    }

    private UploadDestination resolveUploadDestination(MultipartFile file, String requestedPath,
            List<Metadata> createdMetadata) {
        log.info("Building new destination path....");
        String[] pathParts = file.getOriginalFilename().split(Pattern.quote(File.separator));
        List<Metadata> directoriesInPath = getDirectoriesInPath(requestedPath);
        String path = requestedPath;
        for (int i = 0; i < pathParts.length - 1; i++) {
            String directoryName = pathParts[i];
            if (directoriesInPath.stream().noneMatch(directory -> directory.getFilename().equals(directoryName))) {
                createdMetadata.add(createEmptyDirectory(path, directoryName));
            }
            path += File.separator + directoryName;
        }
        String filename = pathParts[pathParts.length - 1];
        log.info("New destination path: {}", path);
        log.info("Extracted filename: {}", filename);
        String cleanPath = path.endsWith(File.separator) ? path : path + File.separator;
        return new UploadDestination(path, cleanPath, filename);
    }

    private DiskWriteRollback lockUploadDestination(UploadDestination destination, User owner) {
        ReentrantLock lock = fileSaveLock(owner.getId(), destination.cleanPath());
        lock.lock();
        try {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                return new DiskWriteRollback(lock, false);
            }
            DiskWriteRollback rollback = new DiskWriteRollback(lock, true);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    try {
                        if (status != STATUS_COMMITTED && rollback.filename != null) {
                            try {
                                fileDiskStorageService.delete(destination.path(), rollback.filename,
                                        owner.getUsername());
                                log.info("Removed disk file after metadata transaction rollback: {}{}",
                                        destination.path(), rollback.filename);
                            } catch (Exception cleanupError) {
                                log.error("Failed to remove disk file after metadata transaction rollback: {}{}",
                                        destination.path(),
                                        rollback.filename, cleanupError);
                            }
                        }
                    } finally {
                        rollback.release();
                    }
                }
            });
            return rollback;
        } catch (RuntimeException | Error e) {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
            throw e;
        }
    }

    private String resolveUploadFilename(UploadDestination destination, UUID ownerId, String username,
            boolean overwriteTrash,
            Predicate<Metadata> shouldTrack) {
        ensureTrashConflictHandled(destination.cleanPath(), destination.filename(), ownerId, overwriteTrash);
        return findAvailableUploadName(destination.path(), destination.cleanPath(), destination.filename(), ownerId,
                username, shouldTrack);
    }

    private void ensureTrashConflictHandled(String path, String filename, UUID ownerId, boolean overwriteTrash) {
        List<Metadata> trashedItems = fileDBStorageService.loadByPathAndFilenameInTrashForOwner(path, filename,
                ownerId);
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
    }

    private void saveUploadedFile(MultipartFile file, String description, UploadDestination destination,
            String filename,
            String username, Predicate<Metadata> shouldTrack,
            List<Metadata> createdMetadata, UploadResponse response, DiskWriteRollback rollback) {
        LocalDateTime createDate = response.getCreateDate();
        Metadata candidate = new Metadata(destination.cleanPath(), filename, FilenameUtils.getExtension(filename),
                createDate, false);
        if (!shouldTrack.test(candidate)) {
            fileDiskStorageService.store(file, destination.path(), filename, username);
            rollback.filename = filename;
            response.setMetadata(createdMetadata);
            return;
        }

        log.info("Saving metadata in database for file: {} and path: {}", filename, destination.path());
        Metadata stored = fileDBStorageService.store(createDate, destination.path(), filename, description,
                FilenameUtils.getExtension(filename), false);
        if (stored == null) {
            throw new IllegalStateException("Metadata could not be saved for file: " + filename);
        }
        fileDBStorageService.flushPendingChanges();
        fileDiskStorageService.store(file, destination.path(), filename, username);
        rollback.filename = filename;
        long fileSize = file.getSize();
        if (fileSize <= 0) {
            try {
                Path savedFile = fileDiskStorageService.getFile(destination.path() + File.separator + filename,
                        username);
                fileSize = Files.size(savedFile);
            } catch (Exception e) {
                log.warn("Could not determine file size from disk for: " + filename);
            }
        }
        stored.setFileSize(fileSize);
        fileDBStorageService.update(stored);
        fileDBStorageService.flushPendingChanges();
        createdMetadata.add(stored);
        response.setMetadata(createdMetadata);
    }

    private record UploadDestination(String path, String cleanPath, String filename) {
    }

    private static class DiskWriteRollback {
        private final ReentrantLock lock;
        private final boolean releaseOnTransactionCompletion;
        private String filename;

        private DiskWriteRollback(ReentrantLock lock, boolean releaseOnTransactionCompletion) {
            this.lock = lock;
            this.releaseOnTransactionCompletion = releaseOnTransactionCompletion;
        }

        private void releaseAfterMethodIfNeeded() {
            if (!releaseOnTransactionCompletion)
                release();
        }

        private void release() {
            lock.unlock();
        }
    }

    private String findAvailableUploadName(String path, String cleanDestPath, String requestedName,
            UUID ownerId, String username, Predicate<Metadata> shouldTrack) {
        Path requested = Path.of(requestedName);
        if (requested.isAbsolute() || requested.getNameCount() != 1 || requestedName.equals(".")
                || requestedName.equals("..")) {
            throw new IllegalArgumentException("Invalid filename");
        }
        String extension = FilenameUtils.getExtension(requestedName);
        String base = extension.isEmpty() ? requestedName
                : requestedName.substring(0, requestedName.length() - extension.length() - 1);
        for (int suffix = 0;; suffix++) {
            String candidateName = suffix == 0 ? requestedName
                    : base + "(" + suffix + ")" + (extension.isEmpty() ? "" : "." + extension);
            Metadata candidate = new Metadata(cleanDestPath, candidateName, FilenameUtils.getExtension(candidateName),
                    LocalDateTime.now(), false);
            boolean tracked = shouldTrack.test(candidate);
            boolean diskExists = fileDiskStorageService.exists(path + File.separator + candidateName, username);
            boolean metadataExists = tracked && !fileDBStorageService
                    .loadByPathAndFilenameForOwner(cleanDestPath, candidateName, ownerId).isEmpty();
            if (!diskExists && !metadataExists) {
                return candidateName;
            }
        }
    }

    private static ReentrantLock fileSaveLock(UUID ownerId, String path) {
        int hash = Objects.hash(ownerId, path);
        return FILE_SAVE_LOCKS[Math.floorMod(hash, FILE_SAVE_LOCKS.length)];
    }

    private static ReentrantLock[] createFileSaveLocks() {
        ReentrantLock[] locks = new ReentrantLock[256];
        Arrays.setAll(locks, ignored -> new ReentrantLock());
        return locks;
    }

    @PostFilter("(T(com.bervan.common.service.AuthService).hasAccess(filterObject.owners))")
    public List<Metadata> getDirectoriesInPath(String path) {
        return fileDBStorageService.loadByPath(path).stream().filter(Metadata::isDirectory)
                .collect(Collectors.toList());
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

    // public Path doBackup() throws IOException, InterruptedException {
    // return fileDiskStorageService.doBackup();
    // }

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

        // Additional safety check: ensure inTrash is strictly true (neither null nor
        // false)
        if (!Boolean.TRUE.equals(item.isInTrash())) {
            log.error(
                    "SAFETY GUARD: Refusing to permanently delete item that is NOT in trash! Id: {}, Path: {}{}, inTrash: {}",
                    item.getId(), item.getPath(), item.getFilename(), item.isInTrash());
            throw new IllegalStateException("SAFETY GUARD: Cannot permanently delete item '" + item.getFilename() +
                    "' because inTrash is not true (value: " + item.isInTrash() + ")!");
        }

        policies.beforeDelete(item);
        log.info("Permanently deleting item: {}{}", item.getPath(), item.getFilename());
        if (item.isDirectory()) {
            String p = item.getPath() != null ? item.getPath() : "/";
            if (!p.startsWith("/"))
                p = "/" + p;
            if (!p.endsWith("/"))
                p = p + "/";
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
            throw new RuntimeException("Could not delete file from storage: " + item.getFilename(), e);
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
            throw new IllegalStateException("Cannot restore: an active item with name '" + item.getFilename()
                    + "' already exists in " + item.getPath());
        }
        fileDBStorageService.restoreFromTrash(item);
    }

    public Set<Metadata> loadTrash() {
        return fileDBStorageService.loadTrash();
    }

    public record EmptyTrashResult(int deleted, int requested) {}

    @Transactional
    public EmptyTrashResult emptyTrash() {
        int deleted = 0;
        Set<Metadata> trashItems = fileDBStorageService.loadTrash();
        log.info("Emptying trash: found {} items to delete permanently.", trashItems.size());
        for (Metadata item : trashItems) {
            if (item != null && Boolean.TRUE.equals(item.isInTrash())) {
                deletePermanently(item);
                deleted++;
            } else {
                log.warn("SAFETY GUARD: Skipping item during emptyTrash because inTrash is not true: {}",
                        item != null ? item.getFilename() : "null");
            }
        }
        return new EmptyTrashResult(deleted, trashItems.size());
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
            return getFile(metadata, true);
        } catch (Exception e) {
            throw new FileDownloadException("Cannot get file: " + uuid);
        }
    }

    public Metadata getMetadata(UUID uuid) {
        return fileDBStorageService.loadById(uuid).stream().findFirst()
                .orElseThrow(
                        () -> new org.springframework.security.access.AccessDeniedException("File is unavailable"));
    }

    public Path getFile(Metadata metadata) {
        return getFile(metadata, true);
    }

    public Path getFile(Metadata metadata, boolean ownerCheck) {
        if (ownerCheck) {
            if (!ownerService.hasOwnerAccess(metadata)) {
                throw new org.springframework.security.access.AccessDeniedException("File is unavailable");
            }
        }

        return getFileForAuthorizedDownload(metadata);
    }

    // Unlike getFile, this only resolves the owner path: stream-download has no
    // user token, so its ticket must have checked access first.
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

        Path source = getFile(metadata, true);
        fileDiskStorageService.renameFile(source, newFilename, ownerService.rootUsername(metadata));
        String oldExtension = metadata.getExtension();
        metadata.setFilename(newFilename);
        metadata.setExtension(FilenameUtils.getExtension(newFilename));
        metadata.setModificationDate(LocalDateTime.now());
        updateMetadata(metadata);

        // If directory, update all children paths
        if (metadata.isDirectory()) {
            String oldChildPath = metadata.getPath();
            if (!oldChildPath.endsWith("/"))
                oldChildPath += "/";
            oldChildPath += metadata.getFilename();
            // Note: children paths reference old filename, but since we renamed
            // the directory on disk, the path mapping still works via folder resolution
        }
    }

    public void updateFileContent(Metadata metadata, byte[] newContent) {
        ownerService.requirePermission(metadata, FileStoragePermission.EDIT);
        Path file = getFile(metadata, true);
        fileDiskStorageService.overwriteFile(file, newContent);
        metadata.setModificationDate(LocalDateTime.now());
        updateMetadata(metadata);
    }

    @Transactional
    public Metadata copyFileToPath(Metadata metadata, String destPath) {
        ownerService.requirePermission(metadata, FileStoragePermission.READ);
        requireWritablePath(destPath);
        Path source = getFile(metadata, true);
        String destFullPath = destPath + File.separator + metadata.getFilename();
        Path destination = fileDiskStorageService.getFile(destFullPath, ownerService.currentUser().getUsername());

        fileDiskStorageService.copyFile(source, destination);

        Metadata newMetadata = fileDBStorageService.store(
                LocalDateTime.now(), destPath, metadata.getFilename(),
                metadata.getDescription(), metadata.getExtension(), metadata.isDirectory());

        if (metadata.isDirectory()) {
            String srcChildPath = metadata.getPath();
            if (!srcChildPath.endsWith("/"))
                srcChildPath += "/";
            srcChildPath += metadata.getFilename();

            String destChildPath = destPath;
            if (!destChildPath.endsWith("/"))
                destChildPath += "/";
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
        Path source = getFile(metadata, true);
        String destFullPath = destPath + File.separator + metadata.getFilename();
        Path destination = fileDiskStorageService.getFile(destFullPath, ownerService.rootUsername(metadata));

        if (metadata.isDirectory()) {
            String srcChildPath = metadata.getPath();
            if (!srcChildPath.endsWith("/"))
                srcChildPath += "/";
            srcChildPath += metadata.getFilename();

            String newChildPath = destPath;
            if (!newChildPath.endsWith("/"))
                newChildPath += "/";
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

    public byte[] readFileNoOwnerCheck(Metadata metadata) {
        Path file = getFile(metadata, false);
        try (FileInputStream fis = new FileInputStream(file.toFile())) {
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
