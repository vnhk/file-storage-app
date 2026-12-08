package com.bervan.filestorage.service;

import com.bervan.common.user.User;
import com.bervan.common.user.UserRepository;
import com.bervan.filestorage.policy.FileStoragePolicies;
import com.bervan.filestorage.model.Metadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DirectorySynchronizationTest {
    private static final java.util.UUID TEST_USER_ID = java.util.UUID.fromString("00000000-0000-0000-0000-000000000001");
    @TempDir
    Path root;

    private FileDiskStorageService disk() {
        FileDiskStorageService disk = new FileDiskStorageService(users());
        ReflectionTestUtils.setField(disk, "FOLDERS", List.of("main"));
        ReflectionTestUtils.setField(disk, "folderMapping", Map.of("main", root.toString()));
        return disk;
    }

    private UserRepository users() {
        User user = new User();
        user.setId(TEST_USER_ID);
        user.setUsername("test-user");
        UserRepository users = mock(UserRepository.class);
        when(users.findByLockedAccountFalseAndDeletedFalse()).thenReturn(List.of(user));
        return users;
    }

    private LoadStorageAndIntegrateWithDB sync(FileDBStorageService database, FileDiskStorageService disk) {
        return new LoadStorageAndIntegrateWithDB(database, disk, new FileStoragePolicies(List.of()),
                new FileStorageOwnerService(disk, users(), mock(com.bervan.filestorage.repository.MetadataAccessGrantRepository.class)));
    }

    private Path userRoot() throws Exception {
        return Files.createDirectories(root.resolve("test-user"));
    }

    @Test
    void summarizesEachDirectorySeparatelyAtTheFiftyEntryBoundary() {
        LoadStorageAndIntegrateWithDB sync = sync(mock(FileDBStorageService.class), disk());
        List<Metadata> entries = new java.util.ArrayList<>();
        for (int i = 0; i < 51; i++) {
            entries.add(new Metadata("/Large/", "file-" + i, null, LocalDateTime.MIN, false));
        }
        for (int i = 0; i < 50; i++) {
            entries.add(new Metadata("/Small/", "file-" + i, null, LocalDateTime.MIN, false));
        }
        String description = ReflectionTestUtils.invokeMethod(sync, "describeBatch", entries);
        assertNotNull(description);
        assertTrue(description.contains("/Large/ (51 entries)"));
        assertFalse(description.contains("/Large/file-"));
        for (int i = 0; i < 50; i++) {
            assertTrue(description.contains("/Small/file-" + i));
        }
    }

    @Test
    void scansOnlySelectedSubtreeAndPreservesRepeatedNames() throws Exception {
        Path userRoot = userRoot();
        Files.createDirectories(userRoot.resolve("Photos/Photos"));
        Files.writeString(userRoot.resolve("Photos/Photos/Photos"), "test");
        Files.createDirectories(userRoot.resolve("PhotosOther"));
        Files.writeString(userRoot.resolve("PhotosOther/outside.txt"), "test");

        List<Metadata> files = disk().getAllFilesInFolder("/Photos/");
        assertEquals(2, files.size());
        assertTrue(files.stream().anyMatch(m -> m.getPath().equals("/Photos/Photos/")
                && m.getFilename().equals("Photos")));
        assertTrue(files.stream().allMatch(m -> m.getPath().startsWith("/Photos/")));
        assertEquals(5, disk().getAllFilesInFolder("/").size());
    }

    @Test
    void restoresExistingTrashRecordsAndQueriesOnlySelectedSubtree() throws Exception {
        Files.createDirectories(userRoot().resolve("Photos"));
        Files.writeString(userRoot().resolve("Photos/picture.txt"), "test");
        Metadata trashed = new Metadata("/Photos/", "picture.txt", "txt", LocalDateTime.now(), false);
        trashed.setInTrash(true);
        trashed.setInTrashStartDate(LocalDateTime.now());
        FileDBStorageService db = mock(FileDBStorageService.class);
        when(db.loadAllByPathPrefixForOwnerOrUnassigned("/Photos/", TEST_USER_ID)).thenReturn(Set.of(trashed));
        LoadStorageAndIntegrateWithDB sync = sync(db, disk());

        sync.synchronizeStorageWithDB("/Photos");

        assertFalse(trashed.isInTrash());
        assertNull(trashed.getInTrashStartDate());
        verify(db).loadAllByPathPrefixForOwnerOrUnassigned("/Photos/", TEST_USER_ID);
        verify(db).updateBatch(List.of(trashed));
        assertEquals(4L, trashed.getFileSize());
        assertNotNull(trashed.getModificationDate());
        verify(db, never()).load();
        verify(db, never()).insertBatch(anyList());
        verify(db, never()).deleteBatchPermanently(anyList());
    }

    @Test
    void refreshesExistingFileAttributesWithoutChangingItsDescription() throws Exception {
        Files.createDirectories(userRoot().resolve("Photos"));
        Files.writeString(userRoot().resolve("Photos/picture.txt"), "updated");
        Metadata existing = new Metadata("/Photos/", "picture.txt", "txt", LocalDateTime.MIN, false);
        existing.setFileSize(1L);
        existing.setDescription("Keep this description");
        FileDBStorageService db = mock(FileDBStorageService.class);
        when(db.loadAllByPathPrefixForOwnerOrUnassigned("/Photos/", TEST_USER_ID)).thenReturn(Set.of(existing));
        sync(db, disk())
                .synchronizeStorageWithDB("/Photos/");
        assertEquals(7L, existing.getFileSize());
        assertEquals("Keep this description", existing.getDescription());
        assertNotNull(existing.getModificationDate());
        assertEquals("test-user", existing.getStorageOwner().getUsername());
        assertTrue(existing.getOwners().stream().anyMatch(owner -> TEST_USER_ID.equals(owner.getId())));
        verify(db).updateBatch(List.of(existing));
    }

    @Test
    void rejectsTraversalBeforeReadingOrChangingMetadata() {
        FileDBStorageService db = mock(FileDBStorageService.class);
        LoadStorageAndIntegrateWithDB sync = sync(db, disk());
        assertThrows(IllegalArgumentException.class, () -> sync.synchronizeStorageWithDB("/../outside"));
        verifyNoInteractions(db);
    }

    @Test
    void unavailableStorageRootStopsSynchronizationBeforeDatabaseChanges() {
        FileDBStorageService db = mock(FileDBStorageService.class);
        FileDiskStorageService disk = disk();
        ReflectionTestUtils.setField(disk, "folderMapping", Map.of("main", root.resolve("missing").toString()));
        LoadStorageAndIntegrateWithDB sync = sync(db, disk);
        assertThrows(RuntimeException.class, () -> sync.synchronizeStorageWithDB("/"));
        verifyNoInteractions(db);
    }
}
