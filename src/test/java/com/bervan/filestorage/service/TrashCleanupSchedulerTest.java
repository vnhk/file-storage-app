package com.bervan.filestorage.service;

import com.bervan.common.service.SystemUserExecutor;
import com.bervan.common.user.User;
import com.bervan.common.user.UserRepository;
import com.bervan.filestorage.model.Metadata;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TrashCleanupSchedulerTest {
    @Test
    void cleanupRequiresSystemAccountAndStillSkipsLiveFiles() {
        var users = mock(UserRepository.class);
        var files = mock(FileServiceManager.class);
        var db = mock(FileDBStorageService.class);
        var scheduler = new TrashCleanupScheduler(files, db, new SystemUserExecutor(users));
        assertThrows(IllegalStateException.class, scheduler::cleanupExpiredTrash);
        verifyNoInteractions(files, db);

        User system = new User();
        system.setUsername("COMMON_USER");
        system.setLockedAccount(true);
        system.setRole("ROLE_USER");
        when(users.findByUsername("COMMON_USER")).thenReturn(Optional.of(system));
        Metadata expired = new Metadata();
        expired.setInTrash(true);
        when(db.findExpiredTrash(any())).thenReturn(List.of(new Metadata(), expired));
        scheduler.cleanupExpiredTrash();
        verify(files).deletePermanently(same(expired));
        verifyNoMoreInteractions(files);
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }
}
