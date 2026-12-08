package com.bervan.filestorage.model;

import com.bervan.common.user.User;
import jakarta.persistence.*;

import java.util.UUID;

@Entity
@Table(name = "MetadataAccessGrant", uniqueConstraints = @UniqueConstraint(
        name = "uk_metadata_access_grant_user", columnNames = {"metadata_id", "user_id"}))
public class MetadataAccessGrant {
    @Id
    private UUID id;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "metadata_id", nullable = false)
    private Metadata metadata;

    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    private boolean canRead;
    private boolean canEdit;
    private boolean canDelete;
    private boolean canMove;

    public MetadataAccessGrant() {}

    public MetadataAccessGrant(Metadata metadata, User user) {
        this.metadata = metadata;
        this.user = user;
    }

    @PrePersist
    void assignId() {
        if (id == null) id = UUID.randomUUID();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public Metadata getMetadata() { return metadata; }
    public void setMetadata(Metadata metadata) { this.metadata = metadata; }
    public User getUser() { return user; }
    public void setUser(User user) { this.user = user; }
    public boolean isCanRead() { return canRead; }
    public void setCanRead(boolean canRead) { this.canRead = canRead; }
    public boolean isCanEdit() { return canEdit; }
    public void setCanEdit(boolean canEdit) { this.canEdit = canEdit; }
    public boolean isCanDelete() { return canDelete; }
    public void setCanDelete(boolean canDelete) { this.canDelete = canDelete; }
    public boolean isCanMove() { return canMove; }
    public void setCanMove(boolean canMove) { this.canMove = canMove; }
}
