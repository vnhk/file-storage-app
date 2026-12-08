package com.bervan.filestorage.dto;

public record FileStoragePermissionRequest(boolean read, boolean edit, boolean delete, boolean move) {
}
