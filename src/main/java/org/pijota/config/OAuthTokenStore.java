package org.pijota.config;

import org.pijota.util.ErrorUtil;
import org.pijota.util.PijotaHome;
import org.pijota.util.Util;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

public final class OAuthTokenStore {
    private static final Logger logger = LoggerFactory.getLogger(OAuthTokenStore.class);

    private static final Object UPDATES = new Object();
    private final Path authFile;
    private final Map<String, Entry> tokens;

    public OAuthTokenStore() {
        this(PijotaHome.resolve("auth.json"));
    }

    OAuthTokenStore(Path authFile) {
        this.authFile = authFile;
        this.tokens = loadAll(authFile);
    }

    /**
     * Returns a valid access token, refreshing it automatically if expired. Returns null if no token is available or
     * refresh fails.
     */
    public synchronized String getAccessToken(String provider) {
        var entry = tokens.get(provider);
        if (entry == null)
            return null;
        if (!entry.isExpired())
            return entry.access();
        return tryRefresh(provider, entry);
    }

    public synchronized String getRefreshToken(String provider) {
        var entry = tokens.get(provider);
        return entry != null ? entry.refresh() : null;
    }

    public synchronized String getAccountId(String provider) {
        var entry = tokens.get(provider);
        return entry != null ? entry.accountId() : null;
    }

    public void save(String provider, String accessToken, String refreshToken, long expiresAt, String accountId,
                                    String tokenUrl, String clientId) {
        update(stored -> stored.put(provider, new Entry(accessToken, refreshToken, expiresAt, accountId, tokenUrl,
                                        clientId)));
    }

    public synchronized boolean hasToken(String provider) {
        return tokens.containsKey(provider);
    }

    public void remove(String provider) {
        update(stored -> stored.remove(provider));
    }

    /**
     * Refreshes an expired login, coordinating with every other pijota on this machine.
     *
     * <p>
     * Refresh tokens are single-use: the provider rotates them on every refresh. The parent and its sub-agents, or two
     * terminals, used to refresh the same expired token at once; the loser's request was rejected, and it answered by
     * deleting the login, written over the winner's freshly rotated one. Under the lock, a refresh token that is no
     * longer the stored one means another process already refreshed, and its result is simply taken.
     */
    private String tryRefresh(String provider, Entry entry) {
        if (entry.refresh() == null || entry.refresh().isBlank())
            return null;
        if (entry.tokenUrl() == null || entry.tokenUrl().isBlank())
            return null;
        return update(stored -> {
            var current = stored.get(provider);
            if (current == null || !entry.refresh().equals(current.refresh())) {
                // Another process refreshed (or logged out) first; its outcome stands.
                return current != null && !current.isExpired() ? current.access() : null;
            }
            try {
                var result = OAuthLogin.refreshToken(entry.tokenUrl(), entry.clientId(), entry.refresh());
                // A response without a new refresh token leaves the old one valid; dropping it logs the user out
                // at the next expiry.
                String refresh = result.refreshToken() != null && !result.refreshToken().isBlank()
                                                ? result.refreshToken()
                                                : entry.refresh();
                stored.put(provider, new Entry(result.accessToken(), refresh, result.expiresAt(), result.accountId(),
                                                entry.tokenUrl(), entry.clientId()));
                return result.accessToken();
            } catch (OAuthLogin.RefreshRejectedException e) {
                stored.remove(provider); // revoked or expired for good: clear it so the user is asked to log in
                logger.warn("OAuth refresh token for {} was rejected; cleared it, re-login required", provider);
            } catch (Exception e) {
                // transient (network, 5xx): keep the login, the next request tries again
                logger.warn("OAuth token refresh for {} failed: {}", provider, ErrorUtil.message(e));
            }
            return null;
        });
    }

    /**
     * Applies a change to the stored logins as they are on disk now, not as this process last read them, under a lock
     * every pijota on the machine takes: writing back a stale snapshot would erase what another process saved since.
     */
    private <T> T update(Function<Map<String, Entry>, T> change) {
        // One JVM-wide monitor as well as the file lock: stores are created freely (one per key lookup), and a second
        // FileChannel lock on the same file inside one JVM does not wait, it throws OverlappingFileLockException.
        // This store's own monitor first, always: getAccessToken already holds it when a refresh lands here.
        synchronized (this) {
            synchronized (UPDATES) {
                try {
                    Files.createDirectories(authFile.getParent());
                    try (var channel = FileChannel.open(authFile.resolveSibling(authFile.getFileName() + ".lock"),
                                                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                                                    var ignored = channel.lock()) {
                        tokens.clear();
                        tokens.putAll(loadAll(authFile));
                        T result = change.apply(tokens);
                        persist();
                        return result;
                    }
                } catch (IOException e) {
                    logger.warn("Failed to update auth tokens: {}", ErrorUtil.message(e));
                    return null;
                }
            }
        }
    }

    private void persist() throws IOException {
        Util.restrictToOwner(authFile.getParent());
        // Atomic write (tmp + rename): a crash or full disk mid-write must never truncate auth.json; a corrupt file
        // reads as empty and silently logs out every OAuth provider (refresh tokens lost).
        String json = Util.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(tokens);
        Path tmp = authFile.resolveSibling(authFile.getFileName() + ".tmp");
        Files.writeString(tmp, json);
        Util.restrictToOwner(tmp);
        Util.replaceFile(tmp, authFile);
        Util.restrictToOwner(authFile); // OAuth access/refresh tokens, owner-only
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Entry> loadAll(Path authFile) {
        try {
            if (!Files.exists(authFile))
                return new HashMap<>();
            var type = Util.MAPPER.getTypeFactory().constructMapType(Map.class, String.class, Entry.class);
            Map<String, Entry> map = Util.MAPPER.readValue(authFile.toFile(), type);
            return new HashMap<>(map != null ? map : Collections.emptyMap());
        } catch (Exception e) {
            // corrupt auth.json otherwise silently logs everyone out; say so (no token contents, just the reason)
            logger.warn("Could not read stored auth tokens ({}); starting with an empty store", ErrorUtil.message(e));
            return new HashMap<>();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Entry(String access, String refresh, long expires, @JsonProperty("account_id") String accountId,
                                    @JsonProperty("token_url") String tokenUrl,
                                    @JsonProperty("client_id") String clientId) {
        public boolean isExpired() {
            return expires > 0 && System.currentTimeMillis() > expires;
        }
    }
}
