package com.example.website.module.music.infrastructure.persistence;

import com.example.website.module.music.domain.UserQqAccount;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserQqAccountRepository extends JpaRepository<UserQqAccount, Long> {
    /** Scalar projection avoids loading the encrypted credential LOB for revocation checks. */
    @Query("select a.bindingId from UserQqAccount a where a.userId = :userId")
    java.util.Optional<String> findBindingId(@Param("userId") Long userId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            "update UserQqAccount a set a.bindingId = :next, a.encryptedCredential ="
                + " :encrypted, a.version = a.version + 1 where a.userId = :userId and a.bindingId"
                + " = :expected")
    int replaceIfCurrent(
            @Param("userId") Long userId,
            @Param("expected") String expected,
            @Param("next") String next,
            @Param("encrypted") String encrypted);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
            "update UserQqAccount a set a.encryptedCredential = :encrypted, a.version ="
                + " a.version + 1 where a.userId = :userId and a.bindingId = :expected")
    int updateIfCurrent(
            @Param("userId") Long userId,
            @Param("expected") String expected,
            @Param("encrypted") String encrypted);

    @Query("select a.userId from UserQqAccount a")
    java.util.List<Long> findAllUserIds();
}
