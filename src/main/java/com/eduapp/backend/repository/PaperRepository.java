package com.eduapp.backend.repository;

import com.eduapp.backend.model.PaperType;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import com.eduapp.backend.model.Paper;

public interface PaperRepository extends JpaRepository<Paper, Long> {

    // SCALE-3: server-side search + pagination (e.g. custom-bundle paper picker) so the
    // client never loads the whole papers table as it grows.
    Page<Paper> findByNameContainingIgnoreCase(String name, Pageable pageable);

    /** Custom-bundle picker: text in name or description, optional type, optional "in a past-paper bundle". */
    @Query("select p from Paper p where "
            + "(lower(p.name) like lower(concat('%', :q, '%')) or lower(coalesce(p.description, '')) like lower(concat('%', :q, '%'))) "
            + "and (:type is null or p.type = :type) "
            + "and (:pastOnly = false or exists (select b.id from Paper p2 join p2.bundles b where p2 = p and b.isPastPaper = true))")
    Page<Paper> searchForPicker(@Param("q") String q, @Param("type") PaperType type,
            @Param("pastOnly") boolean pastOnly, Pageable pageable);
}