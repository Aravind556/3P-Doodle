package com._P_Doodle.Backend.Repository;

import com._P_Doodle.Backend.Model.SavedStencil;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SavedStencilRepository extends JpaRepository<SavedStencil, UUID> {

    /** Everything the list shows; the lines (hundreds of KB each) stay in the database. */
    record Item(UUID id, String preview, Instant createdAt) {}

    @Query("SELECT new com._P_Doodle.Backend.Repository.SavedStencilRepository$Item(s.id, s.preview, s.createdAt) "
            + "FROM SavedStencil s WHERE s.userId = :userId ORDER BY s.createdAt DESC")
    List<Item> findItems(@Param("userId") UUID userId);

    Optional<SavedStencil> findByIdAndUserId(UUID id, UUID userId);

    long countByUserId(UUID userId);

    @Modifying
    @Query("DELETE FROM SavedStencil s WHERE s.id = :id AND s.userId = :userId")
    int deleteOwned(@Param("id") UUID id, @Param("userId") UUID userId);
}
