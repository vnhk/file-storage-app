package com.bervan.filestorage.service;

import com.bervan.common.user.User;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.repository.MetadataRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.domain.PageImpl;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StartupMetadataLoaderTest {
    @Test void reportsRejectedMetadataWhileKeepingValidOwnerRows(@TempDir Path temp) throws Exception {
        var repository = mock(MetadataRepository.class);
        var disk = mock(FileDiskStorageService.class);
        var owner = new User();
        owner.setId(UUID.randomUUID());
        owner.setUsername("owner");
        var missing = new Metadata(UUID.randomUUID(), "/Photos/", "absent.tif", "tif", false);
        var unknown = new Metadata(UUID.randomUUID(), "/Photos/", "unknown.jpg", "jpg", false);
        var valid = new Metadata(UUID.randomUUID(), "/Photos/", "here.jpg", "jpg", false);
        missing.setStorageOwner(owner);
        valid.setStorageOwner(owner);
        when(disk.getFile("/Photos/absent.tif", "owner")).thenReturn(temp.resolve("absent.tif"));
        when(disk.getFile("/Photos/here.jpg", "owner")).thenReturn(Files.createFile(temp.resolve("here.jpg")));
        when(repository.findByPathStartingWithAndInTrashFalse(eq("/Photos/"), any()))
                .thenReturn(new PageImpl<>(List.of(missing, unknown, valid)));
        Map<UUID, String> rejected = new HashMap<>();
        var grouped = new StartupMetadataLoader(repository, disk).load("/Photos",
                (row, reason) -> rejected.put(row.getId(), reason));
        assertEquals(Map.of(missing.getId(), "missing-file", unknown.getId(), "missing-owner"), rejected);
        assertEquals(List.of(valid), grouped.get(owner));
    }
}
