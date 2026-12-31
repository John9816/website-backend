package com.example.website.module.music.application;

import com.example.website.common.BusinessException;
import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.module.music.api.dto.QqAccountView;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Session manager for QQ Music QR login, mirroring QishuiAccountService. */
@Service
public class QqAccountService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QqAccountService.class);
    private final Clock clock;
    private final QqAuthClient client;
    private final QqCredentialStore store;
    private final Cache<Long, Session> sessions =
            Caffeine.newBuilder().maximumSize(1000).expireAfterWrite(3, TimeUnit.MINUTES).build();
    private final Cache<Long, Long> lastStarts =
            Caffeine.newBuilder().maximumSize(10000).expireAfterWrite(10, TimeUnit.SECONDS).build();
    private final ReentrantLock[] locks = new ReentrantLock[64];

    @org.springframework.beans.factory.annotation.Autowired
    public QqAccountService(QqAuthClient client, QqCredentialStore store) {
        this(client, store, Clock.systemUTC());
    }

    QqAccountService(QqAuthClient client, QqCredentialStore store, Clock clock) {
        this.client = client;
        this.store = store;
        this.clock = clock;
        for (int i = 0; i < locks.length; i++) locks[i] = new ReentrantLock();
    }

    public QqAccountView start(Long userId) {
        return locked(userId, () -> {
            store.requireConfigured();
            Long last = lastStarts.getIfPresent(userId);
            if (last != null && clock.millis() - last < 1000)
                throw new BusinessException(429, "请稍后再发起扫码");
            lastStarts.put(userId, clock.millis());
            String expectedBinding = store.load(userId)
                    .map(QqCredentialStore.StoredCredential::getBindingId).orElse(null);
            QqAuthClient.LoginStart start = client.start();
            Session s = new Session(start, expectedBinding, Instant.now(clock).plusSeconds(180));
            sessions.put(userId, s);
            return view(s, true);
        });
    }

    public QqAccountView poll(Long userId, String sessionId) {
        return locked(userId, () -> {
            Session s = sessions.getIfPresent(userId);
            if (s == null || !s.id.equals(sessionId))
                throw new BusinessException(404, "扫码会话不存在或已过期");
            if (!s.expiresAt.isAfter(Instant.now(clock))) {
                sessions.invalidate(userId);
                throw new BusinessException(404, "扫码会话已过期");
            }
            if ("confirmed".equals(s.status)) return view(s, false);
            if (s.credential != null) { persist(userId, s); return view(s, false); }
            if (clock.millis() < s.nextPoll) return view(s, false);
            s.nextPoll = clock.millis() + 2000;
            QqAuthClient.PollResult result = client.poll(s.qrsig);
            if ("confirmed".equals(result.status)) {
                try {
                    s.credential = client.complete(result.checkSigUrl);
                } catch (RuntimeException ex) {
                    // Mark the exchange failed before propagating any client error.
                    s.status = "failed";
                    throw ex;
                }
                persist(userId, s);
            } else {
                s.status = result.status; // new / scanned / expired / refused
            }
            return view(s, false);
        });
    }

    public QqAccountView account(Long userId) {
        return store.load(userId)
                .map(s -> accountView(s.getCredential()))
                .orElseGet(() -> {
                    QqAccountView v = new QqAccountView();
                    v.setStatus("unbound");
                    return v;
                });
    }

    public QqAccountView refresh(Long userId) {
        return locked(userId, () -> {
            QqCredentialStore.StoredCredential saved = store.load(userId)
                    .orElseThrow(() -> new BusinessException(409, "QQ 音乐账号尚未绑定"));
            QqCredential updated = client.refresh(saved.getCredential());
            if (!store.replaceIfCurrent(userId, saved.getBindingId(), updated))
                throw new BusinessException(409, "绑定已变更，请刷新后重试");
            return accountView(updated);
        });
    }

    public void delete(Long userId) {
        locked(userId, () -> {
            sessions.invalidate(userId);
            store.delete(userId);
            return null;
        });
    }

    private <T> T locked(Long userId, Supplier<T> operation) {
        Objects.requireNonNull(userId);
        ReentrantLock lock = locks[Math.floorMod(userId.hashCode(), locks.length)];
        if (!lock.tryLock()) throw new MusicBusinessException(MusicErrorCode.SERVICE_BUSY);
        try (MusicRequestBudget.Scope ignored = MusicRequestBudget.start(20, TimeUnit.SECONDS)) {
            return operation.get();
        } finally {
            lock.unlock();
        }
    }

    private void persist(Long userId, Session s) {
        if (!store.bindIfCurrent(userId, s.expectedBinding, s.credential)) {
            sessions.invalidate(userId);
            throw new BusinessException(409, "绑定已变更，请重新扫码");
        }
        s.status = "confirmed";
    }

    private QqAccountView view(Session s, boolean includeQr) {
        QqAccountView v = "confirmed".equals(s.status) && s.credential != null
                ? accountView(s.credential) : new QqAccountView();
        v.setStatus(s.status);
        v.setSessionId(s.id);
        v.setSessionExpiresAt(s.expiresAt);
        v.setPollIntervalSeconds(2);
        if (includeQr) {
            v.setQrcode(s.qrcode);
        }
        return v;
    }

    private QqAccountView accountView(QqCredential c) {
        QqAccountView v = new QqAccountView();
        v.setBound(true);
        v.setNickname(c.getNickname());
        v.setAvatarUrl(c.getAvatarUrl());
        v.setExpiresAt(c.getExpiresAt());
        boolean expired = c.getExpiresAt() != null && !c.getExpiresAt().isAfter(Instant.now(clock));
        v.setStatus(expired ? "expired" : "bound");
        return v;
    }

    private static final class Session {
        final String id = UUID.randomUUID().toString();
        final String expectedBinding;
        final String qrsig;
        final String qrcode;
        final Instant expiresAt;
        String status = "new";
        long nextPoll;
        QqCredential credential;

        Session(QqAuthClient.LoginStart start, String expectedBinding, Instant expiresAt) {
            this.qrsig = start.qrsig;
            this.qrcode = start.qrcode;
            this.expectedBinding = expectedBinding;
            this.expiresAt = expiresAt;
        }
    }
}
