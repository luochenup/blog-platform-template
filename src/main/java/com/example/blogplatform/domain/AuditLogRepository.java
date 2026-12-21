package com.example.blogplatform.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AuditLogRepository extends JpaRepository<AuditLog, Long> {

    Page<AuditLog> findAllByOrderByAtDescIdDesc(Pageable pageable);

    @Query("select count(a) from AuditLog a where a.at >= :from")
    long countSince(@Param("from") java.time.Instant from);
}
