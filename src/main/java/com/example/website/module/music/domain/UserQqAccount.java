package com.example.website.module.music.domain;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;
import javax.persistence.Version;
import java.time.Instant;

/** Encrypted-at-rest QQ Music account credential, one row per website user. */
@Entity
@Table(name = "user_qq_account")
@Getter
@Setter
@NoArgsConstructor
public class UserQqAccount {
    @Id
    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "encrypted_credential", nullable = false, columnDefinition = "LONGTEXT")
    private String encryptedCredential;

    @Column(name = "binding_id", nullable = false, length = 36)
    private String bindingId;

    @Version
    @Column(nullable = false)
    private Long version;
}
