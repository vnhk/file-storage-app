# File Storage App - Project Notes

> **IMPORTANT**: Keep this file updated when making significant changes to the codebase. This file serves as persistent memory between Claude Code sessions.

## Overview
Web-based file management system with dual storage: files on disk + metadata in database. Supports upload, download, folder organization, copy/move, and file editing. Built with Spring Boot (REST API).

## Key Architecture

### Entities

#### Metadata
- `id: UUID`, `filename: String`, `path: String`, `isDirectory: boolean`
- `extension: String`, `createDate`, `modificationDate`
- `storageOwner: User` identifies the immutable primary disk root owner; its physical folder is `<configured storage root>/<username>/` while metadata paths remain logical paths such as `/Documents/`.
- `owners` includes the primary `storageOwner` and users explicitly granted access. The primary owner is always added to this collection when metadata is saved.
- `description: String` (max 2000), `fileSize: Long`
- Unique constraint on (storageOwner, path, filename), allowing the same logical path in different user roots.
- Extends `BervanOwnedBaseEntity`

### Services

#### FileServiceManager (Primary Orchestrator)
- `save(MultipartFile, description, path)` - upload single file
- `saveAndExtractZip(...)` - upload + extract ZIP
- `renameFile(Metadata, newName)`, `updateFileContent(Metadata, newContent)`
- `copyFileToPath(Metadata, destPath)`, `moveFileToPath(Metadata, destPath)`
- `delete(Metadata)` - cascades for directories
- `loadByPath(String)`, `getDirectoriesInPath(String)`
- `readFile(Metadata)` - read file bytes

#### FileDiskStorageService (Disk I/O)
- Config: `file.service.storage.folders`, `file.service.folder.automapping`, `file.service.storage.folders.mapping`
- Auto-mapping routes paths to different storage folders (e.g., `/Movies/*` → `/mnt/movies`)
- Handles filename conflicts by appending `(1)`, `(2)`, etc.
- Metadata-backed reads, edits, moves, and deletes resolve the physical root from `Metadata.storageOwner`, never from the logged-in user.
- Unscoped new uploads use the authenticated user as the new metadata's primary storage owner.

#### Explicit sharing permissions
- `POST /api/files/{id}/shares/{username}` grants read-only access to an item; for a folder it grants access recursively to active descendants.
- `PUT /api/files/{id}/permissions/{username}` accepts `{ "read": true, "edit": false, "delete": false, "move": false }` and replaces that user's rights recursively for a folder.
- `GET /api/files/{id}/permissions` lists rights on the selected item; `DELETE /api/files/{id}/shares/{username}` revokes them recursively.
- Only the primary storage owner can manage access. `owners` remains a compatibility index; `MetadataAccessGrant` is authoritative for each permission.
- Shared rows remain at their existing logical paths. `MetadataDto` includes the primary storage owner, and `GET /api/files?path=...&storageOwnerId=...` can disambiguate identical paths across roots.
- `storageOwner` stays fixed through the API. Other users receive only the individual read/edit/delete/move rights granted to them.
- Hibernate `ddl-auto=update` creates the `storage_owner_id` column, owner-scoped unique key, and `MetadataAccessGrant` table at startup. Synchronization loads metadata for the current storage owner plus unassigned legacy records, assigns the current owner to those records, and matches them with disk files. Run `src/main/resources/sql/metadata-storage-owner-migration.sql` once after Hibernate's schema update to remove the old global unique index.

#### FileDBStorageService (Database)
- Store/update/delete metadata, batch operations
- `StartupMetadataLoader` reads active metadata by configured logical root without owner-access filtering, in ordered pages of 1000. It groups valid records by `storageOwner`, logs and skips rows without an owner or physical item, and never creates metadata during startup.

#### LoadStorageAndIntegrateWithDB (Sync)
- `synchronizeStorageWithDB(directory)` - synchronizes disk contents and metadata within a directory and its descendants; "/" covers all storage roots
- Batch processing (100 items/batch)
- Explicit synchronization restores matching trashed records whose files remain on disk.
- Metadata is queried by the normalized directory prefix, including a trailing slash.

### REST API
- `GET /file-storage-app/files/download?uuid={uuid}` - download file, supports byte ranges

### Views

#### AbstractFileStorageView
- Route: `/file-storage-app/files` (+ `?path=...`)
- Grid: icon+filename, size, date; hierarchical navigation with `../`
- Floating toolbar: Upload (single/folder), New Folder, Sync, Download ZIP, Copy, Move, Delete, Rename, Edit Description, Edit Text Files, View Details

#### File Viewers (pluggable `FileViewer` interface)
- `PDFViewer`, `PictureViewer`, `VideoViewer`
- `TextViewer`: .json, .txt, .vtt, .srt, .html, .css, .js, .xml, .csv — inline editing for files ≤ 2MB

#### UploadComponent
- Tabbed: single file vs. folder upload; optional ZIP extraction
- Async processing with progress tracking

#### FolderPickerDialog
- Browse directory tree for copy/move target selection

## Configuration
```properties
file.service.storage.folders=main,backup
file.service.folder.automapping=documents:/Documents/*;/Files/Documents/*
file.service.storage.folders.mapping=main:./storage/main,backup:./storage/backup
global-tmp-dir.file-storage-relative-path=tmp
```

## Important Notes
1. Dual storage: files live on disk; injected `FileStoragePolicy` implementations may exclude file metadata while retaining directories.
2. Path-based routing determines storage location via configurable patterns
3. Async operations (sync, delete, copy, move) run in background with notifications
4. Spring Security `@PostFilter` for row-level access control
5. Soft deletes via `deleted` flag

### Module-specific tracking policies
- `FileStoragePolicy` is a module-neutral extension point with operation-local tracking filters and hooks before explicit permanent file/directory deletion. With no policies, all metadata is tracked.
- `FileStoragePolicies` combines injected policies. Directories always retain metadata; policy implementations must not depend on `FileServiceManager` to avoid circular wiring.
- Uploads and ZIP imports apply tracking filters after writing files. ZIP entry names are supplied to the filter before extraction, so playlist order does not affect tracking.
- Synchronization removes existing excluded records using `FileDBStorageService.removeFileMetadataOnly`, never physical deletion or deletion hooks. This cleanup is scoped to the selected directory and descendants.
- `FileDirectoryContents` supplements active metadata with intentionally untracked disk files for ZIP exports and folder size calculations. Trashed records and unrelated unsynchronized files remain excluded.
- `GET /api/files/untracked-extensions?path=...` exposes policy extension hints for the file browser notice without exposing physical paths.
- `FileZipImportService` owns ZIP extraction; the public facade methods remain on `FileServiceManager`.
