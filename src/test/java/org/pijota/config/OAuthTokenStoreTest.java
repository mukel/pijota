package org.pijota.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class OAuthTokenStoreTest {

    @Test
    void entryNotExpiredWhenExpiresIsZero() {
        var entry = new OAuthTokenStore.Entry("token", "refresh", 0, "acc1", null, null);
        assertFalse(entry.isExpired());
    }

    @Test
    void entryExpiredWhenPastTimestamp() {
        var past = System.currentTimeMillis() - 60_000;
        var entry = new OAuthTokenStore.Entry("token", "refresh", past, "acc1", null, null);
        assertTrue(entry.isExpired());
    }

    @Test
    void entryNotExpiredWhenFutureTimestamp() {
        var future = System.currentTimeMillis() + 60_000;
        var entry = new OAuthTokenStore.Entry("token", "refresh", future, "acc1", null, null);
        assertFalse(entry.isExpired());
    }

    @Test
    void saveAndRetrieveToken(@TempDir Path tmp) {
        var authFile = tmp.resolve("auth.json");
        var store = new OAuthTokenStore(authFile);
        store.save("openai", "access-1", "refresh-1", 0, "acc-1", null, null);

        assertEquals("access-1", store.getAccessToken("openai"));
        assertEquals("refresh-1", store.getRefreshToken("openai"));
        assertEquals("acc-1", store.getAccountId("openai"));
    }

    @Test
    void removeClearsToken(@TempDir Path tmp) {
        var authFile = tmp.resolve("auth.json");
        var store = new OAuthTokenStore(authFile);
        store.save("openai", "access-1", "refresh-1", 0, null, null, null);
        store.remove("openai");

        assertNull(store.getAccessToken("openai"));
    }

    @Test
    void returnsNullForUnknownProvider(@TempDir Path tmp) {
        var authFile = tmp.resolve("auth.json");
        var store = new OAuthTokenStore(authFile);
        assertNull(store.getAccessToken("unknown"));
        assertNull(store.getRefreshToken("unknown"));
    }

    @Test
    void expiredTokenWithoutRefreshReturnsNull(@TempDir Path tmp) {
        var authFile = tmp.resolve("auth.json");
        var store = new OAuthTokenStore(authFile);
        var past = System.currentTimeMillis() - 60_000;
        store.save("openai", "access-1", null, past, null, null, null);

        assertNull(store.getAccessToken("openai"));
    }

    @Test
    void tokensSurviveAPersistenceRoundTrip(@TempDir Path tmp) {
        var authFile = tmp.resolve("auth.json");
        new OAuthTokenStore(authFile).save("openai", "access-1", "refresh-1", 0, "acc-1", "https://t", "cid");

        var reloaded = new OAuthTokenStore(authFile); // reads the file written by save()
        assertEquals("access-1", reloaded.getAccessToken("openai"));
        assertEquals("refresh-1", reloaded.getRefreshToken("openai"));
        assertEquals("acc-1", reloaded.getAccountId("openai"));
    }

    @Test
    void saveOverwritesAnExistingProvider(@TempDir Path tmp) {
        var store = new OAuthTokenStore(tmp.resolve("auth.json"));
        store.save("openai", "old", "r", 0, null, null, null);
        store.save("openai", "new", "r2", 0, null, null, null);
        assertEquals("new", store.getAccessToken("openai"));
        assertEquals("r2", store.getRefreshToken("openai"));
    }

    @Test
    void loadIsResilientToMissingAndCorruptFiles(@TempDir Path tmp) throws Exception {
        assertNull(new OAuthTokenStore(tmp.resolve("absent.json")).getAccessToken("openai"));

        var corrupt = tmp.resolve("corrupt.json");
        Files.writeString(corrupt, "{ this is not valid json");
        assertDoesNotThrow(() -> new OAuthTokenStore(corrupt).getAccessToken("openai"));
    }

    // ---- refresh: a token endpoint that rotates single-use refresh tokens, like OpenAI's ----

    private static final long EXPIRED = 1; // epoch + 1ms: long past

    /** Serves the refresh grant; {@code answer} maps the posted refresh token to (status, body). */
    private static HttpServer tokenEndpoint(Function<String, Object[]> answer) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String token = form.replaceAll(".*refresh_token=([^&]*).*", "$1");
            Object[] reply = answer.apply(token);
            byte[] body = ((String) reply[1]).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders((Integer) reply[0], body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        return server;
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
    }

    /**
     * Two pijotas holding the same expired login (a parent and its sub-agent): the first refresh rotates the token, so
     * the second one's is spent. It used to be rejected, and answered by deleting the login the first had just saved.
     */
    @Test
    void aSecondProcessTakesTheRotatedTokenInsteadOfLoggingEveryoneOut(@TempDir Path tmp) throws Exception {
        Set<String> spent = new HashSet<>();
        var server = tokenEndpoint(token -> spent.add(token)
                                        ? new Object[] {200,
                                                "{\"access_token\":\"access-2\",\"refresh_token\":\"refresh-2\"}"}
                                        : new Object[] {400, "{\"error\":\"invalid_grant\"}"});
        try {
            var authFile = tmp.resolve("auth.json");
            new OAuthTokenStore(authFile).save("openai-codex", "access-1", "refresh-1", EXPIRED, null, url(server),
                                            "cid");
            var parent = new OAuthTokenStore(authFile);
            var subAgent = new OAuthTokenStore(authFile); // both read the expired login before either refreshed

            assertEquals("access-2", parent.getAccessToken("openai-codex"));
            assertEquals("access-2", subAgent.getAccessToken("openai-codex"), "takes the rotated login, no refresh");
            assertEquals("refresh-2", new OAuthTokenStore(authFile).getRefreshToken("openai-codex"),
                                            "and the file still holds it");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRejectedRefreshClearsTheLogin(@TempDir Path tmp) throws Exception {
        var server = tokenEndpoint(token -> new Object[] {401, "{\"error\":\"invalid_grant\"}"});
        try {
            var authFile = tmp.resolve("auth.json");
            var store = new OAuthTokenStore(authFile);
            store.save("openai-codex", "access-1", "refresh-1", EXPIRED, null, url(server), "cid");

            assertNull(store.getAccessToken("openai-codex"));
            assertNull(new OAuthTokenStore(authFile).getRefreshToken("openai-codex"), "so the user is asked to log in");
        } finally {
            server.stop(0);
        }
    }

    /** A 500 whose body happens to say "400" is still an outage, not a revoked login. */
    @Test
    void aTransientRefreshFailureKeepsTheLogin(@TempDir Path tmp) throws Exception {
        var server = tokenEndpoint(token -> new Object[] {500, "upstream returned 400 bytes of nonsense"});
        try {
            var authFile = tmp.resolve("auth.json");
            var store = new OAuthTokenStore(authFile);
            store.save("openai-codex", "access-1", "refresh-1", EXPIRED, null, url(server), "cid");

            assertNull(store.getAccessToken("openai-codex"));
            assertEquals("refresh-1", new OAuthTokenStore(authFile).getRefreshToken("openai-codex"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRefreshThatReturnsNoNewRefreshTokenKeepsTheOldOne(@TempDir Path tmp) throws Exception {
        var server = tokenEndpoint(token -> new Object[] {200, "{\"access_token\":\"access-2\"}"});
        try {
            var store = new OAuthTokenStore(tmp.resolve("auth.json"));
            store.save("openai-codex", "access-1", "refresh-1", EXPIRED, null, url(server), "cid");

            assertEquals("access-2", store.getAccessToken("openai-codex"));
            assertEquals("refresh-1", store.getRefreshToken("openai-codex"));
        } finally {
            server.stop(0);
        }
    }

    /** Each process writes back the file as it is now, not the snapshot it read at startup. */
    @Test
    void aSaveDoesNotEraseWhatAnotherProcessSavedSince(@TempDir Path tmp) {
        var authFile = tmp.resolve("auth.json");
        var first = new OAuthTokenStore(authFile);
        var second = new OAuthTokenStore(authFile);

        first.save("openai-codex", "a", "r", 0, null, null, null);
        second.save("anthropic", "b", "r", 0, null, null, null);

        var reloaded = new OAuthTokenStore(authFile);
        assertEquals("a", reloaded.getAccessToken("openai-codex"));
        assertEquals("b", reloaded.getAccessToken("anthropic"));
    }

    /**
     * Stores are created freely, one per key lookup. Two updating at once inside one JVM used to throw
     * OverlappingFileLockException from the file lock, which no caller expects.
     */
    @Test
    void storesInOneProcessUpdateConcurrently(@TempDir Path tmp) throws Exception {
        var authFile = tmp.resolve("auth.json");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            var saves = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 40; i++) {
                int n = i;
                saves.add(pool.submit(() -> new OAuthTokenStore(authFile).save("p" + (n % 4), "a" + n, "r", 0, null,
                                                null, null)));
            }
            for (var save : saves)
                save.get(10, java.util.concurrent.TimeUnit.SECONDS); // rethrows what the save threw
        } finally {
            pool.shutdownNow();
        }
        var reloaded = new OAuthTokenStore(authFile);
        for (int p = 0; p < 4; p++)
            assertNotNull(reloaded.getAccessToken("p" + p), "no save was lost");
    }
}
