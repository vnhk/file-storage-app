package com.bervan.filestorage.service;

import com.bervan.filestorage.model.Metadata;
import com.bervan.common.user.User;
import com.bervan.filestorage.repository.MetadataRepository;
import com.bervan.logging.JsonLogger;
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.io.File;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class FileDBStorageService {
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "file-storage");
    private final MetadataRepository fileEntityRepository;
    private final FileStorageOwnerService ownerService;

    public FileDBStorageService(MetadataRepository fileEntityRepository, FileStorageOwnerService ownerService) {
        this.fileEntityRepository = fileEntityRepository;
        this.ownerService = ownerService;
    }

    public Metadata store(LocalDateTime createDate, String path, String originalFilename, String description,
                          String extension, boolean isDirectory) {
        User rootOwner = ownerService.currentUser();
        Metadata fileEntity = new Metadata();
        fileEntity.setStorageOwner(rootOwner);
        fileEntity.addOwner(rootOwner);
        fileEntity.setCreateDate(createDate);
        fileEntity.setFilename(originalFilename);
        fileEntity.setDescription(description);
        if (!path.endsWith(File.separator)) {
            path += File.separator;
        }
        fileEntity.setPath(path);
        fileEntity.setExtension(extension);
        fileEntity.setDirectory(isDirectory);

        return fileEntityRepository.save(fileEntity);
    }

    public Metadata store(Metadata metadata) {
        try {
            if (metadata.getStorageOwner() == null) {
                metadata.setStorageOwner(ownerService.resolveRootOwner(metadata));
            }
            ownerService.ensurePrimaryOwnerInOwners(metadata, metadata.getStorageOwner());
            if (metadata.getCreateDate() == null) metadata.setCreateDate(LocalDateTime.now());
            if (metadata.getPath() != null && !metadata.getPath().endsWith(File.separator)) {
                metadata.setPath(metadata.getPath() + File.separator);
            }
            return fileEntityRepository.save(metadata);
        } catch (Exception e) {
            log.error("File is not saved:", e.getMessage());
        }
        return null;
    }

    public void delete(Metadata metadata) {
        moveToTrash(metadata);
    }

    private String getDirectoryChildPath(Metadata metadata) {
        String p = metadata.getPath() != null ? metadata.getPath() : "/";
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        if (!p.endsWith("/")) {
            p = p + "/";
        }
        return p + metadata.getFilename() + "/";
    }

    public void deletePermanently(Metadata metadata) {
        if (metadata == null) return;
        deletePermanently(metadata, ownerService.rootOwnerId(metadata));
    }

    public void deletePermanently(Metadata metadata, UUID ownerId) {
        if (metadata == null) return;

        // Additional safety check: ensure inTrash is strictly true
        if (!Boolean.TRUE.equals(metadata.isInTrash())) {
            log.error("SAFETY GUARD: Refusing to permanently delete metadata that is NOT in trash! Id: {}, Path: {}{}, inTrash: {}",
                    metadata.getId(), metadata.getPath(), metadata.getFilename(), metadata.isInTrash());
            throw new IllegalStateException("SAFETY GUARD: Cannot permanently delete item because inTrash is not true!");
        }

        log.info("Permanently deleting metadata item: {}{}", metadata.getPath(), metadata.getFilename());
        if (metadata.isDirectory()) {
            String childPath = getDirectoryChildPath(metadata);
            log.info("Permanently deleting metadata directory contents: {}", childPath);
            Set<Metadata> metadatas = loadAllByPathIncludingTrashForOwner(childPath, ownerId);
            for (Metadata m : metadatas) {
                deletePermanently(m, ownerId);
            }
        }
        fileEntityRepository.delete(metadata);
    }

    public void flushPendingChanges() {
        fileEntityRepository.flush();
    }

    public void moveToTrash(Metadata metadata) {
        if (metadata == null) return;
        moveToTrash(metadata, ownerService.rootOwnerId(metadata));
    }

    public void moveToTrash(Metadata metadata, UUID ownerId) {
        if (metadata == null) return;
        log.info("Moving metadata to trash: {}{}", metadata.getPath(), metadata.getFilename());
        if (metadata.isDirectory()) {
            String childPath = getDirectoryChildPath(metadata);
            log.info("Moving metadata directory contents to trash: {}", childPath);
            Set<Metadata> metadatas = loadAllByPathIncludingTrashForOwner(childPath, ownerId);
            for (Metadata m : metadatas) {
                moveToTrash(m, ownerId);
            }
        }
        metadata.setInTrash(true);
        metadata.setInTrashStartDate(LocalDateTime.now());
        fileEntityRepository.save(metadata);
    }

    public void restoreFromTrash(Metadata metadata) {
        if (metadata == null) return;
        restoreFromTrash(metadata, ownerService.rootOwnerId(metadata));
    }

    public void restoreFromTrash(Metadata metadata, UUID ownerId) {
        if (metadata == null) return;
        log.info("Restoring metadata from trash: {}{}", metadata.getPath(), metadata.getFilename());
        if (metadata.isDirectory()) {
            String childPath = getDirectoryChildPath(metadata);
            log.info("Restoring metadata directory contents from trash: {}", childPath);
            Set<Metadata> metadatas = loadAllByPathIncludingTrashForOwner(childPath, ownerId);
            for (Metadata m : metadatas) {
                restoreFromTrash(m, ownerId);
            }
        }
        metadata.setInTrash(false);
        metadata.setInTrashStartDate(null);
        fileEntityRepository.save(metadata);
    }

    public Set<Metadata> load() {
        return filterAccessible(fileEntityRepository.findAll());
    }

    public Set<Metadata> loadAllByPathPrefix(String path) {
        return filterAccessible(fileEntityRepository.findByPathStartingWith(path));
    }

    public Set<Metadata> loadAllByPathPrefixForOwner(String path, UUID ownerId) {
        return filterDirectOwner(fileEntityRepository.findByPathStartingWith(path), ownerId);
    }

    public Set<Metadata> loadAllByPathPrefixForOwnerOrUnassigned(String path, UUID ownerId) {
        return fileEntityRepository.findByPathStartingWith(path).stream()
                .filter(metadata -> metadata.getStorageOwner() == null
                        || ownerId.equals(metadata.getStorageOwner().getId()))
                .collect(java.util.stream.Collectors.toSet());
    }

    public Set<Metadata> loadByPath(String path) {
        return filterAccessible(fileEntityRepository.findByPathAndInTrashFalse(path));
    }

    public Set<Metadata> loadByPathAndStorageOwner(String path, UUID storageOwnerId) {
        return filterAccessible(fileEntityRepository.findByPathAndInTrashFalse(path)).stream()
                .filter(metadata -> storageOwnerId.equals(ownerService.rootOwnerId(metadata)))
                .collect(java.util.stream.Collectors.toSet());
    }

    public Set<Metadata> loadByPathForOwner(String path, UUID ownerId) {
        return filterDirectOwner(fileEntityRepository.findByPathAndInTrashFalse(path), ownerId);
    }

    public Set<Metadata> loadAllByPathIncludingTrash(String path) {
        return filterAccessible(fileEntityRepository.findByPath(path));
    }

    public Set<Metadata> loadAllByPathIncludingTrashForOwner(String path, UUID ownerId) {
        return filterDirectOwner(fileEntityRepository.findByPath(path), ownerId);
    }

    public Set<Metadata> loadTrash() {
        return fileEntityRepository.findByInTrashTrue().stream().filter(ownerService::isRootOwner)
                .collect(java.util.stream.Collectors.toSet());
    }

    public List<Metadata> loadByPathAndFilenameInTrash(String path, String filename) {
        return new ArrayList<>(filterAccessible(
                fileEntityRepository.findByPathAndFilenameAndInTrashTrue(path, filename)));
    }

    public List<Metadata> loadByPathAndFilenameInTrashForOwner(String path, String filename, UUID ownerId) {
        return new ArrayList<>(filterDirectOwner(
                fileEntityRepository.findByPathAndFilenameAndInTrashTrue(path, filename), ownerId));
    }

    public List<Metadata> findExpiredTrash(LocalDateTime cutoff) {
        return fileEntityRepository.findByInTrashTrueAndInTrashStartDateBefore(cutoff);
    }

    public List<Metadata> loadById(UUID id) {
        Optional<Metadata> byId = fileEntityRepository.findById(id);
        if (byId.isPresent() && ownerService.hasOwnerAccess(byId.get())) {
            List<Metadata> res = new ArrayList<>();
            res.add(byId.get());
            return res;
        }
        return new ArrayList<>();
    }

    public List<Metadata> loadByPathAndFilename(String path, String filename) {
        return new ArrayList<>(filterAccessible(fileEntityRepository.findByPathAndFilename(path, filename)));
    }

    public List<Metadata> loadByPathAndFilenameForOwner(String path, String filename, UUID ownerId) {
        return new ArrayList<>(filterDirectOwner(fileEntityRepository.findByPathAndFilename(path, filename), ownerId));
    }

    private Set<Metadata> filterAccessible(Collection<Metadata> metadata) {
        Set<Metadata> accessible = metadata.stream().filter(ownerService::hasOwnerAccess)
                .collect(java.util.stream.Collectors.toSet());
        for (Metadata item : accessible) {
            try {
                User previousStorageOwner = item.getStorageOwner();
                boolean primaryOwnerWasListed = previousStorageOwner != null && item.getOwners().stream()
                        .anyMatch(owner -> previousStorageOwner.getId().equals(owner.getId()));
                User rootOwner = ownerService.resolveRootOwner(item);
                ownerService.ensurePrimaryOwnerInOwners(item, rootOwner);
                if (previousStorageOwner == null || !primaryOwnerWasListed) {
                    fileEntityRepository.save(item);
                }
            } catch (IllegalStateException ignored) {
                // Ambiguous legacy metadata remains visible to its listed users but requires an explicit owner migration.
            }
        }
        return accessible;
    }

    private Set<Metadata> filterDirectOwner(Collection<Metadata> metadata, UUID ownerId) {
        return metadata.stream().filter(item -> {
                    try {
                        return ownerId.equals(ownerService.rootOwnerId(item));
                    } catch (RuntimeException e) {
                        return false;
                    }
                })
                .collect(java.util.stream.Collectors.toSet());
    }

    public Metadata createEmptyDirectory(String path, String value) {
        return store(LocalDateTime.now(), path, value, null, null, true);
    }

    public Metadata update(Metadata data) {
        if (data == null || data.getId() == null) {
            throw new RuntimeException("Unable to update Metadata! Id is null!");
        }
        if (data.getStorageOwner() == null) {
            data.setStorageOwner(ownerService.resolveRootOwner(data));
        }
        ownerService.ensurePrimaryOwnerInOwners(data, data.getStorageOwner());
        return fileEntityRepository.save(data);
    }

    @Transactional
    public void deleteBatchPermanently(List<Metadata> batch) {
        batch.forEach(this::delete);
        batch.forEach(this::deletePermanently); // each batch in one transaction
    }

    /**
     * Removes file records when a policy excludes them from metadata tracking.
     * This is not a user-requested deletion: physical files must remain available.
     * Bypasses trash and recursive metadata deletion; directory records are rejected
     * because they are still needed for navigation and explicit folder deletion.
     */
    @Transactional
    public void removeFileMetadataOnly(List<Metadata> files) {
        if (files.stream().anyMatch(Metadata::isDirectory)) {
            throw new IllegalArgumentException("Directory metadata cannot be untracked");
        }
        files.forEach(fileEntityRepository::delete);
    }

    @Transactional
    public void updateBatch(List<Metadata> batch) {
        batch.forEach(this::update);
    }

    @Transactional
    public void insertBatch(List<Metadata> batch) {
        User rootOwner = ownerService.currentUser();
        for (Metadata metadata : batch) {
            metadata.setStorageOwner(rootOwner);
            metadata.addOwner(rootOwner);
            fileEntityRepository.save(metadata);
        }
    }
}
