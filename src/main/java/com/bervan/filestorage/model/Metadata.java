package com.bervan.filestorage.model;

import com.bervan.common.model.BervanOwnedBaseEntity;
import com.bervan.common.model.PersistableTableOwnedData;
import com.bervan.common.user.User;
import com.bervan.history.model.AbstractBaseHistoryEntity;
import jakarta.persistence.*;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.UUID;

@Entity
@Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)
@Table(
        name = "Metadata",
        uniqueConstraints = @UniqueConstraint(name = "uk_metadata_storage_owner_path_filename",
                columnNames = {"storage_owner_id", "path", "filename"})
)
@EqualsAndHashCode(callSuper = false)//intentional false
public class Metadata extends BervanOwnedBaseEntity<UUID> implements PersistableTableOwnedData<UUID> {
    @Id
    private UUID id;
    private String filename;
    private String path;
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "storage_owner_id")
    private User storageOwner;
    private boolean isDirectory;
    private String extension;
    private LocalDateTime createDate;
    @Size(max = 2000)
    private String description;
    private LocalDateTime modificationDate;
    private Long fileSize;
    private boolean encrypted;
    private String encryptionIv;
    private String encryptionSalt;
    private String encryptionVerifier;
    @Column(name = "in_trash", nullable = false)
    private boolean inTrash = false;
    @Column(name = "in_trash_start_date")
    private LocalDateTime inTrashStartDate;

    public Metadata() {

    }

    public Metadata(String path, String filename, String extension, LocalDateTime createDate, boolean isDirectory) {
        this.path = path;
        this.filename = filename;
        this.extension = extension;
        this.createDate = createDate;
        this.isDirectory = isDirectory;
    }

    public Metadata(UUID id, String path, String filename, String extension, boolean isDirectory) {
        this.id = id;
        this.path = path;
        this.filename = filename;
        this.extension = extension;
        this.isDirectory = isDirectory;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public User getStorageOwner() {
        return storageOwner;
    }

    public void setStorageOwner(User storageOwner) {
        this.storageOwner = storageOwner;
    }

    public boolean isDirectory() {
        return isDirectory;
    }

    public void setDirectory(boolean directory) {
        isDirectory = directory;
    }

    public String getExtension() {
        return extension;
    }

    public void setExtension(String extension) {
        this.extension = extension;
    }

    public String getFilename() {
        return filename;
    }

    public void setFilename(String filename) {
        this.filename = filename;
    }

    public LocalDateTime getCreateDate() {
        return createDate;
    }

    public void setCreateDate(LocalDateTime createDate) {
        this.createDate = createDate;
    }

    @Override
    public Collection<? extends AbstractBaseHistoryEntity<UUID>> getHistoryEntities() {
        return new ArrayList<>();
    }

    @Override
    public void setHistoryEntities(Collection<? extends AbstractBaseHistoryEntity<UUID>> abstractBaseHistoryEntities) {

    }

    @Override
    public Field getHistoryCollectionField() {
        return null;
    }

    @Override
    public Class<? extends AbstractBaseHistoryEntity<UUID>> getTargetHistoryEntityClass() {
        return null;
    }

    @Override
    public LocalDateTime getModificationDate() {
        return modificationDate;
    }

    @Override
    public void setModificationDate(LocalDateTime modificationDate) {
        this.modificationDate = modificationDate;
    }

    @Override
    public UUID getId() {
        return id;
    }

    @Override
    public void setId(UUID uuid) {
        this.id = uuid;
    }

    @Override
    public String getTableFilterableColumnValue() {
        return filename;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Long getFileSize() {
        return fileSize;
    }

    public void setFileSize(Long fileSize) {
        this.fileSize = fileSize;
    }

    public boolean isEncrypted() {
        return encrypted;
    }

    public void setEncrypted(boolean encrypted) {
        this.encrypted = encrypted;
    }

    public String getEncryptionIv() {
        return encryptionIv;
    }

    public void setEncryptionIv(String encryptionIv) {
        this.encryptionIv = encryptionIv;
    }

    public String getEncryptionSalt() {
        return encryptionSalt;
    }

    public void setEncryptionSalt(String encryptionSalt) {
        this.encryptionSalt = encryptionSalt;
    }

    public String getEncryptionVerifier() {
        return encryptionVerifier;
    }

    public void setEncryptionVerifier(String encryptionVerifier) {
        this.encryptionVerifier = encryptionVerifier;
    }

    public boolean isInTrash() {
        return inTrash;
    }

    public void setInTrash(boolean inTrash) {
        this.inTrash = inTrash;
    }

    public LocalDateTime getInTrashStartDate() {
        return inTrashStartDate;
    }

    public void setInTrashStartDate(LocalDateTime inTrashStartDate) {
        this.inTrashStartDate = inTrashStartDate;
    }

    @Override
    public void setDeleted(Boolean value) {

    }
}
