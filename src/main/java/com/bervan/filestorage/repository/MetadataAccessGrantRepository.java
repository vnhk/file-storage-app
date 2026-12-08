package com.bervan.filestorage.repository;

import com.bervan.filestorage.model.MetadataAccessGrant;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MetadataAccessGrantRepository extends JpaRepository<MetadataAccessGrant, UUID> {
    Optional<MetadataAccessGrant> findByMetadata_IdAndUser_Id(UUID metadataId, UUID userId);
    List<MetadataAccessGrant> findByMetadata_Id(UUID metadataId);
    void deleteByMetadata_IdAndUser_Id(UUID metadataId, UUID userId);
}
