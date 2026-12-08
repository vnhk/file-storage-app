package com.bervan.filestorage.service;

import com.bervan.common.user.User;
import com.bervan.common.user.UserRepository;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.model.MetadataAccessGrant;
import com.bervan.filestorage.model.FileStoragePermission;
import com.bervan.filestorage.repository.MetadataAccessGrantRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.UUID;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class FileStorageOwnerServiceTest {
    private final MetadataAccessGrantRepository grants = mock(MetadataAccessGrantRepository.class);
    private final FileStorageOwnerService ownerService = new FileStorageOwnerService(
            mock(FileDiskStorageService.class), mock(UserRepository.class), grants);

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void resolvesDiskRootFromStorageOwnerAndEnsuresPrimaryOwnerIsInOwners() {
        User rootOwner = user("root-owner");
        Metadata metadata = new Metadata("/Contracts/2025/", "file.pdf", "pdf", LocalDateTime.now(), false);
        metadata.setStorageOwner(rootOwner);

        User resolved = ownerService.resolveRootOwner(metadata);

        assertEquals(rootOwner.getId(), resolved.getId());
        assertTrue(metadata.getOwners().stream().anyMatch(owner -> owner.getId().equals(rootOwner.getId())));
    }

    @Test
    void grantsOwnersCollectionReadAccessButOnlyStorageOwnerCanModify() {
        User rootOwner = user("root-owner");
        User reader = user("reader");
        Metadata metadata = new Metadata("/Contracts/2025/", "file.pdf", "pdf", LocalDateTime.now(), false);
        metadata.setStorageOwner(rootOwner);
        metadata.addOwner(rootOwner);
        metadata.addOwner(reader);

        authenticate(reader);
        assertTrue(ownerService.hasOwnerAccess(metadata));
        assertThrows(AccessDeniedException.class, () -> ownerService.requireWritable(metadata));

        authenticate(rootOwner);
        assertTrue(ownerService.hasOwnerAccess(metadata));
        assertDoesNotThrow(() -> ownerService.requireWritable(metadata));
    }

    @Test
    void enforcesEachGrantedPermissionIndependently() {
        User rootOwner = user("root-owner");
        User recipient = user("recipient");
        Metadata metadata = new Metadata("/Contracts/", "file.pdf", "pdf", LocalDateTime.now(), false);
        metadata.setId(UUID.randomUUID());
        metadata.setStorageOwner(rootOwner);
        metadata.addOwner(rootOwner);
        metadata.addOwner(recipient);
        MetadataAccessGrant grant = new MetadataAccessGrant(metadata, recipient);
        grant.setCanRead(true);
        grant.setCanDelete(true);
        org.mockito.Mockito.when(grants.findByMetadata_IdAndUser_Id(metadata.getId(), recipient.getId()))
                .thenReturn(Optional.of(grant));

        authenticate(recipient);
        assertDoesNotThrow(() -> ownerService.requirePermission(metadata, FileStoragePermission.READ));
        assertDoesNotThrow(() -> ownerService.requirePermission(metadata, FileStoragePermission.DELETE));
        assertThrows(AccessDeniedException.class,
                () -> ownerService.requirePermission(metadata, FileStoragePermission.EDIT));
        assertThrows(AccessDeniedException.class,
                () -> ownerService.requirePermission(metadata, FileStoragePermission.MOVE));
    }

    private User user(String username) {
        User user = new User();
        user.setId(UUID.nameUUIDFromBytes(username.getBytes()));
        user.setUsername(username);
        return user;
    }

    private void authenticate(User user) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }
}
