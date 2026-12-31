package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.domain.UserQqAccount;
import com.example.website.module.music.infrastructure.persistence.UserQqAccountRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-GCM encrypted credential store, mirroring QishuiCredentialStore. */
@Service
public class QqCredentialStore {
    private static final String ENVELOPE_VERSION = "v1";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final UserQqAccountRepository repository;
    private final ObjectMapper mapper;
    private final String encryptionKey;
    private final SecureRandom random = new SecureRandom();

    public QqCredentialStore(
            UserQqAccountRepository repository,
            ObjectMapper mapper,
            @Value("${app.music.qq.encryption-key:}") String encryptionKey) {
        this.repository = repository;
        this.mapper = mapper;
        this.encryptionKey = encryptionKey;
    }

    @Transactional
    public StoredCredential save(Long userId, QqCredential credential) {
        SecretKeySpec key = encryptionKey();
        Objects.requireNonNull(userId, "Website user ID is required");
        Objects.requireNonNull(credential, "QQ credential is required");
        String bindingId = UUID.randomUUID().toString();
        String encrypted = encrypt(userId, bindingId, credential, key);

        UserQqAccount account = repository.findById(userId).orElseGet(UserQqAccount::new);
        account.setUserId(userId);
        account.setBindingId(bindingId);
        account.setEncryptedCredential(encrypted);
        repository.saveAndFlush(account);
        return new StoredCredential(bindingId, credential);
    }

    @Transactional(readOnly = true)
    public Optional<StoredCredential> load(Long userId) {
        SecretKeySpec key = encryptionKey();
        Objects.requireNonNull(userId, "Website user ID is required");
        return repository
                .findById(userId)
                .map(account -> new StoredCredential(
                        account.getBindingId(), decrypt(userId, account, key)));
    }

    @Transactional
    public void delete(Long userId) {
        Objects.requireNonNull(userId, "Website user ID is required");
        repository.findById(userId).ifPresent(repository::delete);
    }

    @Transactional(readOnly = true)
    public boolean isCurrent(Long userId, String bindingId) {
        Objects.requireNonNull(userId, "Website user ID is required");
        Objects.requireNonNull(bindingId, "Binding ID is required");
        return repository.findBindingId(userId).filter(bindingId::equals).isPresent();
    }

    @Transactional
    public boolean bindIfCurrent(Long userId, String expectedBindingId, QqCredential credential) {
        if (expectedBindingId != null)
            return replaceIfCurrent(userId, expectedBindingId, credential);
        if (repository.existsById(userId)) return false;
        String binding = UUID.randomUUID().toString();
        UserQqAccount account = new UserQqAccount();
        account.setUserId(userId);
        account.setBindingId(binding);
        account.setEncryptedCredential(encrypt(userId, binding, credential, encryptionKey()));
        repository.saveAndFlush(account);
        return true;
    }

    public void requireConfigured() {
        encryptionKey();
    }

    @Transactional(readOnly = true)
    public java.util.List<Long> allUserIds() {
        return repository.findAllUserIds();
    }

    @Transactional
    public boolean replaceIfCurrent(Long userId, String expectedBindingId, QqCredential credential) {
        String nextBinding = UUID.randomUUID().toString();
        String encrypted = encrypt(userId, nextBinding, credential, encryptionKey());
        return repository.replaceIfCurrent(userId, expectedBindingId, nextBinding, encrypted) == 1;
    }

    @Transactional
    public boolean updateIfCurrent(Long userId, String bindingId, QqCredential credential) {
        Objects.requireNonNull(bindingId, "Binding ID is required");
        String encrypted = encrypt(userId, bindingId, credential, encryptionKey());
        return repository.updateIfCurrent(userId, bindingId, encrypted) == 1;
    }

    private SecretKeySpec encryptionKey() {
        if (encryptionKey == null || encryptionKey.trim().isEmpty()) {
            throw unavailable("QQ credential encryption is not configured");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encryptionKey.trim());
        } catch (IllegalArgumentException ignored) {
            // Keep sensitive values out of the public error and its cause chain.
            throw unavailable("QQ credential encryption is not configured");
        }
        try {
            if (decoded.length != 32) {
                throw unavailable("QQ credential encryption is not configured");
            }
            return new SecretKeySpec(decoded, "AES");
        } finally {
            Arrays.fill(decoded, (byte) 0);
        }
    }

    private String encrypt(Long userId, String bindingId, QqCredential credential, SecretKeySpec key) {
        byte[] plaintext = null;
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(authenticationData(userId, bindingId));
            plaintext = mapper.writeValueAsBytes(credential);
            byte[] ciphertext = cipher.doFinal(plaintext);
            return ENVELOPE_VERSION
                    + "."
                    + Base64.getEncoder().encodeToString(iv)
                    + "."
                    + Base64.getEncoder().encodeToString(ciphertext);
        } catch (GeneralSecurityException | IOException | IllegalArgumentException ignored) {
            // Keep sensitive values out of the public error and its cause chain.
            throw unavailable("QQ account credential could not be saved");
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
        }
    }

    private QqCredential decrypt(Long userId, UserQqAccount account, SecretKeySpec key) {
        byte[] plaintext = null;
        try {
            if (account.getEncryptedCredential() == null || account.getBindingId() == null) {
                throw new IllegalArgumentException();
            }
            String[] envelope = account.getEncryptedCredential().split("\\.", -1);
            if (envelope.length != 3 || !ENVELOPE_VERSION.equals(envelope[0])) {
                throw new IllegalArgumentException();
            }
            byte[] iv = Base64.getDecoder().decode(envelope[1]);
            byte[] ciphertext = Base64.getDecoder().decode(envelope[2]);
            if (iv.length != IV_BYTES || ciphertext.length < TAG_BITS / Byte.SIZE) {
                throw new IllegalArgumentException();
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(authenticationData(userId, account.getBindingId()));
            plaintext = cipher.doFinal(ciphertext);
            QqCredential credential = mapper.readValue(plaintext, QqCredential.class);
            if (credential == null) throw new IllegalArgumentException();
            return credential;
        } catch (GeneralSecurityException | IOException | IllegalArgumentException ignored) {
            // Keep sensitive values out of the public error and its cause chain.
            throw unavailable("QQ account credential could not be read; please authorize again");
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
        }
    }

    private byte[] authenticationData(Long userId, String bindingId) {
        return ("qq-credential:" + ENVELOPE_VERSION + "\nuserId=" + userId + "\nbindingId=" + bindingId)
                .getBytes(StandardCharsets.UTF_8);
    }

    private MusicBusinessException unavailable(String message) {
        return new MusicBusinessException(MusicErrorCode.MISSING_UPSTREAM_TOKEN, message);
    }

    public static final class StoredCredential {
        private final String bindingId;
        private final QqCredential credential;

        private StoredCredential(String bindingId, QqCredential credential) {
            this.bindingId = bindingId;
            this.credential = credential;
        }

        public String getBindingId() {
            return bindingId;
        }

        public QqCredential getCredential() {
            return credential;
        }
    }
}
