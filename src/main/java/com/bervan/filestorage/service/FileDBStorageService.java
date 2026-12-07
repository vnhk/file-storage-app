package com.bervan.filestorage.service;

import com.bervan.filestorage.model.Metadata;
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

    public FileDBStorageService(MetadataRepository fileEntityRepository) {
        this.fileEntityRepository = fileEntityRepository;
    }

    public Metadata store(LocalDateTime createDate, String path, String originalFilename, String description,
                          String extension, boolean isDirectory) {
        Metadata fileEntity = new Metadata();
        fileEntity.setCreateDate(createDate);
        fileEntity.setFilename(originalFilename);
        fileEntity.setUserName("tmpUser");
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
            return store(LocalDateTime.now(), metadata.getPath(), metadata.getFilename(), metadata.getDescription(), metadata.getExtension(), metadata.isDirectory());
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
            Set<Metadata> metadatas = loadAllByPathIncludingTrash(childPath);
            for (Metadata m : metadatas) {
                deletePermanently(m);
            }
        }
        fileEntityRepository.delete(metadata);
    }

    public void flushPendingChanges() {
        fileEntityRepository.flush();
    }

    public void moveToTrash(Metadata metadata) {
        if (metadata == null) return;
        log.info("Moving metadata to trash: {}{}", metadata.getPath(), metadata.getFilename());
        if (metadata.isDirectory()) {
            String childPath = getDirectoryChildPath(metadata);
            log.info("Moving metadata directory contents to trash: {}", childPath);
            Set<Metadata> metadatas = loadAllByPathIncludingTrash(childPath);
            for (Metadata m : metadatas) {
                moveToTrash(m);
            }
        }
        metadata.setInTrash(true);
        metadata.setInTrashStartDate(LocalDateTime.now());
        fileEntityRepository.save(metadata);
    }

    public void restoreFromTrash(Metadata metadata) {
        if (metadata == null) return;
        log.info("Restoring metadata from trash: {}{}", metadata.getPath(), metadata.getFilename());
        if (metadata.isDirectory()) {
            String childPath = getDirectoryChildPath(metadata);
            log.info("Restoring metadata directory contents from trash: {}", childPath);
            Set<Metadata> metadatas = loadAllByPathIncludingTrash(childPath);
            for (Metadata m : metadatas) {
                restoreFromTrash(m);
            }
        }
        metadata.setInTrash(false);
        metadata.setInTrashStartDate(null);
        fileEntityRepository.save(metadata);
    }

    public Set<Metadata> load() {
        return new HashSet<>(fileEntityRepository.findAll());
    }

    public Set<Metadata> loadAllByPathPrefix(String path) {
        return fileEntityRepository.findByPathStartingWith(path);
    }

    public Set<Metadata> loadByPath(String path) {
        return fileEntityRepository.findByPathAndInTrashFalse(path);
    }

    public Set<Metadata> loadAllByPathIncludingTrash(String path) {
        return fileEntityRepository.findByPath(path);
    }

    public Set<Metadata> loadTrash() {
        return fileEntityRepository.findByInTrashTrue();
    }

    public List<Metadata> loadByPathAndFilenameInTrash(String path, String filename) {
        return fileEntityRepository.findByPathAndFilenameAndInTrashTrue(path, filename);
    }

    public List<Metadata> findExpiredTrash(LocalDateTime cutoff) {
        return fileEntityRepository.findByInTrashTrueAndInTrashStartDateBefore(cutoff);
    }

    public List<Metadata> loadById(UUID id) {
        Optional<Metadata> byId = fileEntityRepository.findById(id);
        if (byId.isPresent()) {
            List<Metadata> res = new ArrayList<>();
            res.add(byId.get());
            return res;
        }
        return new ArrayList<>();
    }

    public List<Metadata> loadByPathAndFilename(String path, String filename) {
        return fileEntityRepository.findByPathAndFilename(path, filename);
    }

    public Metadata createEmptyDirectory(String path, String value) {
        return store(LocalDateTime.now(), path, value, null, null, true);
    }

    public Metadata update(Metadata data) {
        if (data == null || data.getId() == null) {
            throw new RuntimeException("Unable to update Metadata! Id is null!");
        }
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
        for (Metadata metadata : batch) {
            metadata.setUserName("tmpUser");
            fileEntityRepository.save(metadata);
        }
    }
}
