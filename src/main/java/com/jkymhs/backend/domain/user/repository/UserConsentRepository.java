package com.jkymhs.backend.domain.user.repository;

import com.jkymhs.backend.domain.user.entity.ConsentType;
import com.jkymhs.backend.domain.user.entity.UserConsent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;

public interface UserConsentRepository extends JpaRepository<UserConsent, Long> {

    List<UserConsent> findAllByUserId(Long userId);

    @Query("""
            select c.user.id from UserConsent c
            where c.user.id in :userIds and c.consentType in :types and c.agreed = true
            group by c.user.id having count(c) = :typeCount
            """)
    List<Long> findUserIdsAgreedToAll(Collection<Long> userIds, Collection<ConsentType> types, long typeCount);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from UserConsent c where c.user.id = :userId")
    int deleteAllByUserId(Long userId);
}
