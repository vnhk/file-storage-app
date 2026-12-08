package com.bervan.filestorage.service;

import com.bervan.common.user.User;
import com.bervan.common.user.UserRepository;
import com.bervan.filestorage.model.FileStoragePermission;
import com.bervan.filestorage.model.MetadataAccessGrant;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.repository.MetadataAccessGrantRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Resolves each metadata record's primary storage owner and enforces per-user permissions. */
@Service
public class FileStorageOwnerService {
    private final FileDiskStorageService diskStorage;
    private final UserRepository userRepository;
    private final MetadataAccessGrantRepository accessGrantRepository;

    public FileStorageOwnerService(FileDiskStorageService diskStorage, UserRepository userRepository,
                                   MetadataAccessGrantRepository accessGrantRepository) {
        this.diskStorage = diskStorage;
        this.userRepository = userRepository;
        this.accessGrantRepository = accessGrantRepository;
    }

    public User currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof User user) {
            return user;
        }
        List<User> activeUsers = userRepository.findByLockedAccountFalseAndDeletedFalse();
        if (activeUsers.size() == 1) {
            return activeUsers.get(0);
        }
        throw new IllegalStateException("Cannot determine the current File Storage user");
    }

    public User resolveRootOwner(Metadata metadata) {
        if (metadata != null && metadata.getStorageOwner() != null) {
            ensurePrimaryOwnerInOwners(metadata, metadata.getStorageOwner());
            return metadata.getStorageOwner();
        }
        if (metadata == null || metadata.getOwners() == null || metadata.getOwners().isEmpty()) {
            throw new AccessDeniedException("File metadata has no owner");
        }
        List<User> owners = metadata.getOwners().stream()
                .sorted(Comparator.comparing(User::getUsername, Comparator.nullsLast(String::compareTo)))
                .toList();
        if (owners.size() == 1) {
            return setPrimaryOwner(metadata, owners.get(0));
        }

        String itemPath = ensureTrailingSlash(metadata.getPath()) + metadata.getFilename();
        List<User> rootsContainingItem = owners.stream()
                .filter(owner -> diskStorage.exists(itemPath, owner.getUsername()))
                .toList();
        if (rootsContainingItem.size() == 1) {
            return setPrimaryOwner(metadata, rootsContainingItem.get(0));
        }

        throw new IllegalStateException("Cannot determine a unique storage root for metadata " + metadata.getId());
    }

    public String rootUsername(Metadata metadata) {
        return resolveRootOwner(metadata).getUsername();
    }

    public UUID rootOwnerId(Metadata metadata) {
        return resolveRootOwner(metadata).getId();
    }

    public void requireWritable(Metadata metadata) {
        requirePermission(metadata, FileStoragePermission.EDIT);
    }

    public void requirePermission(Metadata metadata, FileStoragePermission permission) {
        if (metadata == null) throw new AccessDeniedException("The current user cannot access this file");
        User rootOwner = resolveRootOwner(metadata);
        User current = currentUser();
        // COMMON_USER is a locked system principal used only by scheduled maintenance.
        if ("COMMON_USER".equals(current.getUsername())) return;
        if (rootOwner.getId().equals(current.getId())) return;
        MetadataAccessGrant grant = findGrant(metadata, current);
        if (grant != null && isGranted(grant, permission)) return;
        throw new AccessDeniedException("The current user does not have " + permission + " permission");
    }

    public boolean hasOwnerAccess(Metadata metadata) {
        if (metadata == null) return false;
        try {
            User current = currentUser();
            if (metadata.getStorageOwner() != null && metadata.getStorageOwner().getId().equals(current.getId())) return true;
            MetadataAccessGrant grant = findGrant(metadata, current);
            if (grant != null) return grant.isCanRead() || grant.isCanEdit() || grant.isCanDelete() || grant.isCanMove();
            return ownersContaining(metadata.getOwners().stream().toList(), current.getId());
        } catch (IllegalStateException e) {
            return false;
        }
    }

    public boolean isRootOwner(Metadata metadata) {
        try {
            return resolveRootOwner(metadata).getId().equals(currentUser().getId());
        } catch (RuntimeException e) {
            return false;
        }
    }

    public void requireWritablePath(String logicalPath, Collection<Metadata> itemsAtPath) {
        requireWritablePath(logicalPath, itemsAtPath, null);
    }

    // Requires edit access to the destination folder and optionally enforces its storage root.
    public void requireWritablePath(String logicalPath, Collection<Metadata> itemsAtPath, UUID expectedRootOwnerId) {
        User current = currentUser();
        if ("COMMON_USER".equals(current.getUsername())) return;
        String normalized = logicalPath == null ? "/" : logicalPath.replace('\\', '/');
        while (normalized.length() > 1 && normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
        if (!normalized.isBlank() && !"/".equals(normalized)) {
            int separator = normalized.lastIndexOf('/');
            String directoryName = normalized.substring(separator + 1);
            String parentPath = separator <= 0 ? "/" : normalized.substring(0, separator + 1);
            for (Metadata item : itemsAtPath) {
                if (item.isDirectory() && directoryName.equals(item.getFilename())
                        && parentPath.equals(item.getPath())) {
                    requirePermission(item, FileStoragePermission.EDIT);
                    if (expectedRootOwnerId != null && !expectedRootOwnerId.equals(rootOwnerId(item))) {
                        throw new AccessDeniedException("Destination folder belongs to a different storage owner");
                    }
                    return;
                }
            }
        }
        List<User> owners = itemsAtPath.stream()
                .filter(item -> !Boolean.TRUE.equals(item.isInTrash()))
                .map(this::resolveRootOwner)
                .distinct()
                .toList();
        if (expectedRootOwnerId != null) {
            if (!expectedRootOwnerId.equals(current.getId())) {
                throw new AccessDeniedException("Destination directory does not grant access to this storage root");
            }
        }
        if (owners.isEmpty() || owners.stream().anyMatch(owner -> owner.getId().equals(current.getId()))) return;
        throw new AccessDeniedException("The current user cannot write to this storage path");
    }

    private MetadataAccessGrant findGrant(Metadata metadata, User user) {
        if (metadata.getId() == null || user.getId() == null) return null;
        return accessGrantRepository.findByMetadata_IdAndUser_Id(metadata.getId(), user.getId()).orElse(null);
    }

    private boolean isGranted(MetadataAccessGrant grant, FileStoragePermission permission) {
        return switch (permission) {
            case READ -> grant.isCanRead() || grant.isCanEdit() || grant.isCanDelete() || grant.isCanMove();
            case EDIT -> grant.isCanEdit();
            case DELETE -> grant.isCanDelete();
            case MOVE -> grant.isCanMove();
        };
    }

    private boolean ownersContaining(List<User> owners, UUID userId) {
        return owners.stream().anyMatch(owner -> userId.equals(owner.getId()));
    }

    public void ensurePrimaryOwnerInOwners(Metadata metadata, User primaryOwner) {
        if (metadata != null && primaryOwner != null && !ownersContaining(metadata.getOwners().stream().toList(), primaryOwner.getId())) {
            metadata.addOwner(primaryOwner);
        }
    }

    private User setPrimaryOwner(Metadata metadata, User primaryOwner) {
        metadata.setStorageOwner(primaryOwner);
        ensurePrimaryOwnerInOwners(metadata, primaryOwner);
        return primaryOwner;
    }

    private String ensureTrailingSlash(String path) {
        if (path == null || path.isBlank()) return "/";
        String normalized = path.startsWith("/") ? path : "/" + path;
        return normalized.endsWith("/") ? normalized : normalized + "/";
    }
}
