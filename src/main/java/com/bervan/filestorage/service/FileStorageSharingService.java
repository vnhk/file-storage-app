package com.bervan.filestorage.service;

import com.bervan.common.user.User;
import com.bervan.common.user.UserRepository;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.model.MetadataAccessGrant;
import com.bervan.filestorage.repository.MetadataAccessGrantRepository;
import com.bervan.filestorage.dto.FileStoragePermissionRequest;
import com.bervan.filestorage.dto.FileStoragePermissionDto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;

/** Manages explicit access grants; Metadata.owners remains a compatibility index of accessible users. */
@Service
public class FileStorageSharingService {
    private final FileDBStorageService database;
    private final FileStorageOwnerService ownerService;
    private final UserRepository userRepository;
    private final MetadataAccessGrantRepository accessGrantRepository;

    public FileStorageSharingService(FileDBStorageService database, FileStorageOwnerService ownerService,
                                    UserRepository userRepository, MetadataAccessGrantRepository accessGrantRepository) {
        this.database = database;
        this.ownerService = ownerService;
        this.userRepository = userRepository;
        this.accessGrantRepository = accessGrantRepository;
    }

    @Transactional
    public void grantReadOnly(Metadata metadata, String username) {
        grant(metadata, username, new FileStoragePermissionRequest(true, false, false, false));
    }

    @Transactional
    public void grant(Metadata metadata, String username, FileStoragePermissionRequest request) {
        requireRootOwner(metadata);
        if (request == null) throw new IllegalArgumentException("Permissions are required");
        User recipient = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + username));
        if (recipient.getId().equals(ownerService.rootOwnerId(metadata))) {
            throw new IllegalArgumentException("The root owner already has full access");
        }
        if (!request.read() && !request.edit() && !request.delete() && !request.move()) {
            updateTree(metadata, recipient, null, false);
            return;
        }
        updateTree(metadata, recipient, request, true);
    }

    @Transactional
    public void revokeReadOnly(Metadata metadata, String username) {
        requireRootOwner(metadata);
        User recipient = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + username));
        updateTree(metadata, recipient, null, false);
    }

    @Transactional(readOnly = true)
    public java.util.List<FileStoragePermissionDto> list(Metadata metadata) {
        requireRootOwner(metadata);
        return accessGrantRepository.findByMetadata_Id(metadata.getId()).stream()
                .map(FileStoragePermissionDto::from).toList();
    }

    private void requireRootOwner(Metadata metadata) {
        if (!ownerService.isRootOwner(metadata)) {
            throw new org.springframework.security.access.AccessDeniedException("Only the primary storage owner can manage access");
        }
    }

    private void updateTree(Metadata metadata, User recipient, FileStoragePermissionRequest request, boolean grant) {
        if (metadata == null || Boolean.TRUE.equals(metadata.isInTrash())) return;
        if (grant) {
            metadata.addOwner(recipient);
            MetadataAccessGrant access = accessGrantRepository.findByMetadata_IdAndUser_Id(metadata.getId(), recipient.getId())
                    .orElseGet(() -> new MetadataAccessGrant(metadata, recipient));
            boolean hasWrite = request.edit() || request.delete() || request.move();
            access.setCanRead(request.read() || hasWrite);
            access.setCanEdit(request.edit());
            access.setCanDelete(request.delete());
            access.setCanMove(request.move());
            accessGrantRepository.save(access);
        } else if (!recipient.getId().equals(ownerService.rootOwnerId(metadata))) {
            metadata.removeOwner(recipient);
            accessGrantRepository.findByMetadata_IdAndUser_Id(metadata.getId(), recipient.getId())
                    .ifPresent(accessGrantRepository::delete);
        }
        database.update(metadata);

        if (!metadata.isDirectory()) return;
        String path = metadata.getPath() == null ? "/" : metadata.getPath();
        if (!path.startsWith("/")) path = "/" + path;
        if (!path.endsWith("/")) path += "/";
        String childPath = "/".equals(path) ? path + metadata.getFilename() + "/" : path + metadata.getFilename() + "/";
        Set<Metadata> children = database.loadAllByPathIncludingTrashForOwner(childPath,
                ownerService.rootOwnerId(metadata));
        children.forEach(child -> updateTree(child, recipient, request, grant));
    }
}
