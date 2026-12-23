package com.bervan.filestorage;

import com.bervan.filestorage.dto.MoveFilesRequest;
import com.bervan.filestorage.model.Metadata;
import com.bervan.filestorage.model.UploadResponse;
import com.bervan.filestorage.service.FileServiceManager;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.mock.web.MockMultipartFile;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class FileStorageTrashTest {
    private final FileServiceManager files = mock(FileServiceManager.class);
    private final FileStorageApiController controller = new FileStorageApiController(files, null, null, null, null, null);

    @Test
    void processesEachItemOnceAndReportsFailuresWithoutStopping() {
        UUID first = UUID.randomUUID(), denied = UUID.randomUUID(), last = UUID.randomUUID();
        Metadata file = new Metadata(), restricted = new Metadata(), folder = new Metadata();
        folder.setDirectory(true);
        when(files.getMetadata(first)).thenReturn(file);
        when(files.getMetadata(denied)).thenReturn(restricted);
        when(files.getMetadata(last)).thenReturn(folder);
        doThrow(new AccessDeniedException("Denied")).when(files).delete(same(restricted));

        var response = controller.moveToTrash(List.of(first, denied, first, last));

        assertEquals(List.of(denied), response.getBody().failedIds());
        assertEquals("2", response.getHeaders().getFirst("X-Completed-Count"));
        assertEquals("3", response.getHeaders().getFirst("X-Requested-Count"));
        verify(files).delete(same(file));
        verify(files).delete(same(folder));
        verify(files).delete(same(restricted));
    }

    @Test
    void rejectsMalformedBatchBeforeMovingAnything() {
        assertEquals(HttpStatus.BAD_REQUEST, controller.moveToTrash(List.of()).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, controller.moveToTrash(Arrays.asList(UUID.randomUUID(), null)).getStatusCode());
        verifyNoInteractions(files);
    }

    @Test
    void singleDeleteStillReturnsForbidden() {
        UUID id = UUID.randomUUID();
        when(files.getMetadata(id)).thenThrow(new AccessDeniedException("Denied"));
        assertEquals(HttpStatus.FORBIDDEN, controller.delete(id).getStatusCode());
    }

    @Test
    void countsUploadedFilesRatherThanMetadataRecords() {
        var first = new MockMultipartFile("files", "one.txt", "text/plain", new byte[]{1});
        var second = new MockMultipartFile("files", "two.txt", "text/plain", new byte[]{2});
        when(files.save(first, "", "/", false)).thenReturn(new UploadResponse(List.of(), null));
        when(files.save(second, "", "/", false)).thenThrow(new AccessDeniedException("Denied"));

        var response = controller.upload("/", "", false, false, List.of(first, second));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("1", response.getHeaders().getFirst("X-Completed-Count"));
        assertEquals("2", response.getHeaders().getFirst("X-Requested-Count"));
    }

    @Test
    void countsOnlyCompletedMovesOnFailure() {
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        when(files.getMetadata(first)).thenReturn(new Metadata());
        when(files.getMetadata(second)).thenThrow(new AccessDeniedException("Denied"));
        var response = controller.moveAll(new MoveFilesRequest(List.of(first, second), "/archive"), null);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("1", response.getHeaders().getFirst("X-Completed-Count"));
        assertEquals("2", response.getHeaders().getFirst("X-Requested-Count"));
    }

    @Test
    void restoreConflictPreservesCompletedCount() {
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        Metadata conflict = new Metadata();
        when(files.getMetadata(first)).thenReturn(new Metadata());
        when(files.getMetadata(second)).thenReturn(conflict);
        doThrow(new IllegalStateException("Conflict")).when(files).restoreFromTrash(same(conflict));
        var response = controller.restoreFromTrash(List.of(first, second));
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("1", response.getHeaders().getFirst("X-Completed-Count"));
    }
}
