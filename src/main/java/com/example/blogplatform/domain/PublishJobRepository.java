package com.example.blogplatform.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PublishJobRepository extends JpaRepository<PublishJob, Long> {

    Page<PublishJob> findAllByOrderByCreatedAtDescIdDesc(Pageable pageable);

    List<PublishJob> findByStatusIn(List<String> statuses);

    Optional<PublishJob> findFirstByStatusOrderByFinishedAtDesc(String status);

    Optional<PublishJob> findFirstByTypeAndStatusOrderByFinishedAtDesc(String type, String status);

    Optional<PublishJob> findFirstByTypeInAndStatusOrderByFinishedAtDesc(Collection<String> types, String status);

    List<PublishJob> findTop20ByStatusOrderByFinishedAtDesc(String status);

    long countByRepairOf(Long repairOf);

    long countByRepairOfAndAutoRepairTrue(Long repairOf);

    List<PublishJob> findByRepairOfOrderByIdAsc(Long repairOf);

    boolean existsByRepairOfAndStatus(Long repairOf, String status);

    Optional<PublishJob> findFirstByRepairOfOrderByIdDesc(Long repairOf);
}
