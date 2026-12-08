package com.bervan.filestorage.dto;

import com.bervan.filestorage.model.MetadataAccessGrant;

public record FileStoragePermissionDto(String username, boolean read, boolean edit, boolean delete, boolean move) {
    public static FileStoragePermissionDto from(MetadataAccessGrant grant) {
        return new FileStoragePermissionDto(grant.getUser().getUsername(), grant.isCanRead(), grant.isCanEdit(),
                grant.isCanDelete(), grant.isCanMove());
    }
}
