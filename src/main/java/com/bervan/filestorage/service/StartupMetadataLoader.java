package com.bervan.filestorage.service;

import com.bervan.common.user.User;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.repository.MetadataRepository;
import com.bervan.logging.JsonLogger;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;

/** Loads module metadata at startup without relying on an authenticated user. */
@Service
public class StartupMetadataLoader {
    private static final int PAGE_SIZE = 1000;
    private final JsonLogger log = JsonLogger.getLogger(getClass(), "file-storage");
    private final MetadataRepository metadataRepository;
    private final FileDiskStorageService diskStorage;

    public StartupMetadataLoader(MetadataRepository metadataRepository, FileDiskStorageService diskStorage) {
        this.metadataRepository = metadataRepository;
        this.diskStorage = diskStorage;
    }

    /** Returns valid records grouped by primary disk owner. */
    public Map<User, List<Metadata>> load(String configuredRoot) {
        return load(configuredRoot, (row, reason) -> {});
    }

    public Map<User, List<Metadata>> load(String configuredRoot, BiConsumer<Metadata, String> rejected) {
        String root = normalizeRoot(configuredRoot);
        String rootName = root.substring(root.lastIndexOf('/') + 1);
        String parentPath = root.lastIndexOf('/') == 0 ? "/" : root.substring(0, root.lastIndexOf('/') + 1);
        String descendantPrefix = root + "/";
        LinkedHashMap<UUID, User> owners = new LinkedHashMap<>();
        LinkedHashMap<UUID, List<Metadata>> grouped = new LinkedHashMap<>();

        try {
            for (Metadata metadata : metadataRepository.findByPathAndFilenameAndInTrashFalse(parentPath, rootName)) {
                include(metadata, owners, grouped, rejected);
            }
        } catch (Exception e) {
            log.error("Failed to load startup root metadata for {}: {}", root, e.getMessage(), e);
        }

        int pageNumber = 0;
        while (true) {
            try {
                Page<Metadata> page = metadataRepository.findByPathStartingWithAndInTrashFalse(
                        descendantPrefix, PageRequest.of(pageNumber, PAGE_SIZE, Sort.by("id").ascending()));
                for (Metadata metadata : page.getContent()) include(metadata, owners, grouped, rejected);
                if (!page.hasNext()) break;
                pageNumber++;
            } catch (Exception e) {
                log.error("Failed to load startup metadata page {} for {}: {}", pageNumber, root, e.getMessage(), e);
                break;
            }
        }

        Map<User, List<Metadata>> result = new LinkedHashMap<>();
        owners.forEach((id, owner) -> result.put(owner, grouped.getOrDefault(id, List.of())));
        if (result.isEmpty()) {
            log.error("No valid startup metadata found for configured root {}", root);
        }
        log.info("Loaded startup metadata for {}: {} owner(s), {} record(s)", root, result.size(),
                result.values().stream().mapToInt(List::size).sum());
        return result;
    }

    private void include(Metadata metadata, Map<UUID, User> owners, Map<UUID, List<Metadata>> grouped,
                         BiConsumer<Metadata, String> rejected) {
        if (metadata.getStorageOwner() == null || metadata.getStorageOwner().getId() == null
                || metadata.getStorageOwner().getUsername() == null) {
            rejected.accept(metadata, "missing-owner");
            log.error("Skipping metadata {} at {}{}: storageOwner is missing", metadata.getId(), metadata.getPath(), metadata.getFilename());
            return;
        }
        User owner = metadata.getStorageOwner();
        try {
            Path physicalPath = diskStorage.getFile(metadata.getPath() + metadata.getFilename(), owner.getUsername());
            boolean exists = metadata.isDirectory() ? Files.isDirectory(physicalPath) : Files.isRegularFile(physicalPath);
            if (!exists) {
                rejected.accept(metadata, "missing-file");
                log.error("Skipping metadata {} for storage owner {}: disk item is missing at {}",
                        metadata.getId(), owner.getUsername(), physicalPath);
                return;
            }
            owners.putIfAbsent(owner.getId(), owner);
            grouped.computeIfAbsent(owner.getId(), ignored -> new ArrayList<>()).add(metadata);
        } catch (Exception e) {
            rejected.accept(metadata, "path-error");
            log.error("Skipping metadata {} for storage owner {}: cannot resolve disk item {}{}: {}",
                    metadata.getId(), owner.getUsername(), metadata.getPath(), metadata.getFilename(), e.getMessage(), e);
        }
    }

    private String normalizeRoot(String configuredRoot) {
        String root = configuredRoot == null || configuredRoot.isBlank() ? "/" : configuredRoot.trim().replace('\\', '/');
        if (!root.startsWith("/")) root = "/" + root;
        while (root.length() > 1 && root.endsWith("/")) root = root.substring(0, root.length() - 1);
        return root;
    }
}
