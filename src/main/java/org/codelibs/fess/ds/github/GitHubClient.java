/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.github;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.core.lang.StringUtil;
import org.codelibs.curl.Curl;
import org.codelibs.curl.CurlException;
import org.codelibs.curl.CurlRequest;
import org.codelibs.curl.CurlResponse;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A GitHub REST and GraphQL client: authentication with a token or as a GitHub App, pagination,
 * rate limits and retries. Every failure is a {@link DataStoreException}.
 */
public class GitHubClient {

    private static final Logger logger = LogManager.getLogger(GitHubClient.class);

    /** The API base URL; GitHub Enterprise Server uses {@code https://host/api/v3}. */
    protected static final String API_URL_PARAM = "api_url";
    /** A personal access token or any other bearer token. */
    protected static final String TOKEN_PARAM = "token";
    /** The GitHub App ID or client ID. */
    protected static final String APP_ID_PARAM = "app_id";
    /** The private key of the GitHub App, in PEM with {@code \n} for line breaks. */
    protected static final String PRIVATE_KEY_PARAM = "private_key";
    /** The installation of the GitHub App. */
    protected static final String INSTALLATION_ID_PARAM = "installation_id";
    /** Retries of a failed request. */
    protected static final String MAX_RETRY_COUNT_PARAM = "max_retry_count";
    /** Seconds a crawl may spend waiting for rate limits. */
    protected static final String MAX_RATE_LIMIT_WAIT_PARAM = "max_rate_limit_wait";
    /** Connection timeout in milliseconds. */
    protected static final String CONNECTION_TIMEOUT_PARAM = "connection_timeout";
    /** Read timeout in milliseconds. */
    protected static final String READ_TIMEOUT_PARAM = "read_timeout";

    private static final String DEFAULT_API_URL = "https://api.github.com";

    private static final Pattern NEXT_LINK = Pattern.compile("<([^>]*)>\\s*;\\s*rel=\"next\"");

    private static final Pattern PEM =
            Pattern.compile("-----BEGIN (RSA )?PRIVATE KEY-----(.+?)-----END (RSA )?PRIVATE KEY-----", Pattern.DOTALL);

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final String apiUrl;
    private final String token;
    private final String appId;
    private final String installationId;
    private final PrivateKey privateKey;
    private final int maxRetryCount;
    private final long maxRateLimitWaitMillis;
    private final int connectionTimeout;
    private final int readTimeout;

    private String installationToken;
    private Instant installationTokenExpiresAt;
    private long rateLimitWaitedMillis;
    private BooleanSupplier alive = () -> true;

    /**
     * Creates a client from the data store parameters. No request is sent.
     *
     * @param paramMap the parameters
     */
    public GitHubClient(final DataStoreParams paramMap) {
        final String url = paramMap.getAsString(API_URL_PARAM, DEFAULT_API_URL).trim().replaceAll("/+$", "");
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new DataStoreException(API_URL_PARAM + " must be an http or https URL.");
        }
        apiUrl = url;
        token = trimToNull(paramMap.getAsString(TOKEN_PARAM));
        appId = trimToNull(paramMap.getAsString(APP_ID_PARAM));
        installationId = trimToNull(paramMap.getAsString(INSTALLATION_ID_PARAM));
        final String pem = trimToNull(paramMap.getAsString(PRIVATE_KEY_PARAM));
        if (token == null) {
            if (appId == null || installationId == null || pem == null) {
                throw new DataStoreException("Set " + TOKEN_PARAM + ", or " + APP_ID_PARAM + ", " + PRIVATE_KEY_PARAM + " and "
                        + INSTALLATION_ID_PARAM + " of a GitHub App.");
            }
            privateKey = parsePrivateKey(pem);
        } else {
            privateKey = null;
        }
        maxRetryCount = (int) getNumber(paramMap, MAX_RETRY_COUNT_PARAM, 3);
        maxRateLimitWaitMillis = getNumber(paramMap, MAX_RATE_LIMIT_WAIT_PARAM, 14400) * 1000L;
        connectionTimeout = (int) getNumber(paramMap, CONNECTION_TIMEOUT_PARAM, 10000);
        readTimeout = (int) getNumber(paramMap, READ_TIMEOUT_PARAM, 30000);
    }

    /**
     * Sets the check which ends a rate limit wait when the crawl is stopped.
     *
     * @param alive returns {@code false} once the crawl is stopped
     */
    public void setAlive(final BooleanSupplier alive) {
        this.alive = alive;
    }

    /**
     * Returns whether the client authenticates as a GitHub App.
     *
     * @return {@code true} for App authentication
     */
    public boolean isAppAuthentication() {
        return token == null;
    }

    /**
     * Returns the API base URL.
     *
     * @return the URL without a trailing slash
     */
    public String getApiUrl() {
        return apiUrl;
    }

    /**
     * Gets one resource.
     *
     * @param path the path below the API URL
     * @return the response
     */
    public JsonNode get(final String path) {
        return send(apiUrl + path, null, this::getToken).body();
    }

    /**
     * Reads every item of a listing, following the {@code Link} header.
     *
     * @param path the path below the API URL, with its query
     * @param arrayField the field holding the items, or {@code null} when the response is the array
     * @param consumer receives each item
     */
    public void forEach(final String path, final String arrayField, final Consumer<JsonNode> consumer) {
        String url = apiUrl + path + (path.indexOf('?') < 0 ? "?" : "&") + "per_page=100";
        while (url != null) {
            final Reply reply = send(url, null, this::getToken);
            final JsonNode items = arrayField == null ? reply.body() : reply.body().path(arrayField);
            if (!items.isArray()) {
                throw new GitHubApiException(0, "GitHub did not return a list for " + toName(url) + ".", null);
            }
            items.forEach(consumer);
            url = getNextUrl(reply.link());
        }
    }

    /**
     * Runs a GraphQL query.
     *
     * @param query the query
     * @param variables its variables
     * @return the {@code data} of the response
     */
    public JsonNode graphql(final String query, final Map<String, Object> variables) {
        final String url = apiUrl.endsWith("/api/v3") ? apiUrl.substring(0, apiUrl.length() - 3) + "/graphql" : apiUrl + "/graphql";
        final String body;
        try {
            body = objectMapper.writeValueAsString(Map.of("query", query, "variables", variables));
        } catch (final JsonProcessingException e) {
            throw new DataStoreException("Failed to build a GraphQL request.", e);
        }
        while (true) {
            final Reply reply = send(url, body, this::getToken);
            final JsonNode errors = reply.body().path("errors");
            if (errors.isEmpty()) {
                return reply.body().path("data");
            }
            if (!"RATE_LIMITED".equals(errors.path(0).path("type").asText())) {
                throw new GitHubApiException(reply.status(),
                        "The GraphQL query failed: " + errors.path(0).path("message").asText("unknown error"), null);
            }
            waitForRateLimit(reply.rateLimitWait() > 0 ? reply.rateLimitWait() : 60_000L);
        }
    }

    /** A successful response, or the facts of a failed one. */
    private record Reply(int status, JsonNode body, String link, long rateLimitWait) {
    }

    private Reply send(final String url, final String body, final Supplier<String> bearer) {
        int retries = 0;
        while (true) {
            // asked for on every attempt: a rate limit wait can outlast an installation token
            final String authorization = "Bearer " + bearer.get();
            final CurlRequest request = (body == null ? Curl.get(url) : Curl.post(url).body(body)).header("Authorization", authorization)
                    .header("Accept", "application/vnd.github+json")
                    .header("Content-Type", "application/json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "fess-ds-github")
                    .timeout(connectionTimeout, readTimeout);
            // a redirect would carry the token to wherever it points
            request.onConnect((req, con) -> con.setInstanceFollowRedirects(false));
            int status = 0;
            Throwable cause = null;
            try (CurlResponse response = request.execute()) {
                status = response.getHttpStatusCode();
                final long wait = getRateLimitWait(response);
                if (status >= 200 && status < 300) {
                    try (InputStream in = response.getContentAsStream()) {
                        return new Reply(status, objectMapper.readTree(in), response.getHeaderValue("link"), wait);
                    }
                }
                if ((status == 403 || status == 429) && wait > 0) {
                    waitForRateLimit(wait);
                    continue;
                }
                if (status < 500) {
                    throw new GitHubApiException(status, "GitHub returned HTTP " + status + " for " + toName(url) + ".", null);
                }
            } catch (final CurlException | IOException e) {
                cause = e;
            }
            if (retries >= maxRetryCount) {
                throw new GitHubApiException(status, "Failed to access " + toName(url)
                        + (cause == null ? ": HTTP " + status : " (" + cause.getClass().getSimpleName() + ")") + ".", cause);
            }
            pause(1000L << retries);
            retries++;
        }
    }

    /**
     * Returns how long a response asks to wait because of a rate limit.
     *
     * @param response the response
     * @return milliseconds, or 0 when no rate limit is reported
     */
    private long getRateLimitWait(final CurlResponse response) {
        final String retryAfter = response.getHeaderValue("retry-after");
        if (retryAfter != null && retryAfter.matches("\\d{1,9}")) {
            return Math.max(1L, Long.parseLong(retryAfter)) * 1000L;
        }
        final String reset = response.getHeaderValue("x-ratelimit-reset");
        if ("0".equals(response.getHeaderValue("x-ratelimit-remaining")) && reset != null && reset.matches("\\d{1,12}")) {
            return Math.max(1000L, (Long.parseLong(reset) + 1) * 1000L - System.currentTimeMillis());
        }
        // a secondary rate limit may come without either header
        if (response.getHttpStatusCode() == 429 || response.getHttpStatusCode() == 403 && isSecondaryRateLimit(response)) {
            return 60_000L;
        }
        return 0L;
    }

    private boolean isSecondaryRateLimit(final CurlResponse response) {
        try {
            return response.getContentAsString().contains("secondary rate limit");
        } catch (final CurlException e) {
            return false;
        }
    }

    /**
     * Waits for a rate limit, within the budget of the crawl.
     *
     * @param millis how long GitHub asks to wait
     */
    private void waitForRateLimit(final long millis) {
        if (rateLimitWaitedMillis + millis > maxRateLimitWaitMillis) {
            throw new GitHubApiException(429, "The GitHub rate limit needs a longer wait than " + MAX_RATE_LIMIT_WAIT_PARAM + " allows.",
                    null);
        }
        rateLimitWaitedMillis += millis;
        logger.info("Waiting {}ms for the GitHub rate limit.", millis);
        pause(millis);
    }

    private void pause(final long millis) {
        sleep(millis);
        if (!alive.getAsBoolean()) {
            throw new DataStoreException("The crawl was stopped.");
        }
    }

    /**
     * Returns the current time.
     *
     * @return now
     */
    protected Instant now() {
        return Instant.now();
    }

    /**
     * Sleeps, waking early when the crawl is stopped.
     *
     * @param millis how long to sleep
     */
    protected void sleep(final long millis) {
        final long end = System.currentTimeMillis() + millis;
        long remaining = millis;
        while (remaining > 0 && alive.getAsBoolean()) {
            try {
                Thread.sleep(Math.min(remaining, 1000L));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DataStoreException("Interrupted while waiting for GitHub.", e);
            }
            remaining = end - System.currentTimeMillis();
        }
    }

    private String getNextUrl(final String link) {
        if (link == null) {
            return null;
        }
        final Matcher matcher = NEXT_LINK.matcher(link);
        if (!matcher.find()) {
            return null;
        }
        final URI base = URI.create(apiUrl);
        final URI next = URI.create(matcher.group(1));
        if (!base.getScheme().equalsIgnoreCase(next.getScheme()) || !Objects.equals(base.getHost(), next.getHost())
                || base.getPort() != next.getPort()) {
            throw new GitHubApiException(0, "The next page link of GitHub points to another server than " + API_URL_PARAM + ".", null);
        }
        return matcher.group(1);
    }

    private String getToken() {
        if (token != null) {
            return token;
        }
        if (installationToken == null || now().plusSeconds(300).isAfter(installationTokenExpiresAt)) {
            final JsonNode response =
                    send(apiUrl + "/app/installations/" + installationId + "/access_tokens", "{}", this::createJwt).body();
            installationToken = response.path("token").asText(null);
            if (installationToken == null) {
                throw new GitHubApiException(0, "GitHub returned no installation token.", null);
            }
            try {
                installationTokenExpiresAt = Instant.parse(response.path("expires_at").asText());
            } catch (final DateTimeParseException e) {
                throw new GitHubApiException(0, "GitHub returned no expiry for the installation token.", e);
            }
        }
        return installationToken;
    }

    private String createJwt() {
        final long now = Instant.now().getEpochSecond();
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        try {
            final String content = encoder.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
                    + encoder.encodeToString(objectMapper.writeValueAsBytes(Map.of("iat", now - 60, "exp", now + 540, "iss", appId)));
            final Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(privateKey);
            signature.update(content.getBytes(StandardCharsets.US_ASCII));
            return content + "." + encoder.encodeToString(signature.sign());
        } catch (final GeneralSecurityException | JsonProcessingException e) {
            throw new DataStoreException("Failed to sign the GitHub App token request.", e);
        }
    }

    /**
     * Reads a PEM private key, either PKCS#8 or the PKCS#1 form GitHub hands out.
     *
     * @param value the PEM, with real or escaped line breaks
     * @return the key
     */
    private static PrivateKey parsePrivateKey(final String value) {
        final Matcher matcher = PEM.matcher(value.replace("\\n", "\n"));
        if (!matcher.find()) {
            throw new DataStoreException(PRIVATE_KEY_PARAM + " is not an unencrypted PEM private key.");
        }
        try {
            byte[] der = Base64.getMimeDecoder().decode(matcher.group(2));
            if (matcher.group(1) != null) {
                der = toPkcs8(der);
            }
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (final IllegalArgumentException | GeneralSecurityException e) {
            throw new DataStoreException(PRIVATE_KEY_PARAM + " cannot be read as an RSA private key.");
        }
    }

    /** Wraps a PKCS#1 RSAPrivateKey into a PKCS#8 PrivateKeyInfo. */
    private static byte[] toPkcs8(final byte[] pkcs1) {
        // version 0, then the rsaEncryption algorithm identifier
        final byte[] header = { 0x02, 0x01, 0x00, 0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01,
                0x01, 0x01, 0x05, 0x00 };
        return der(0x30, header, der(0x04, pkcs1));
    }

    private static byte[] der(final int tag, final byte[]... contents) {
        int length = 0;
        for (final byte[] content : contents) {
            length += content.length;
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        if (length < 128) {
            out.write(length);
        } else {
            final int size = (32 - Integer.numberOfLeadingZeros(length) + 7) / 8;
            out.write(0x80 | size);
            for (int i = size - 1; i >= 0; i--) {
                out.write(length >>> 8 * i);
            }
        }
        for (final byte[] content : contents) {
            out.writeBytes(content);
        }
        return out.toByteArray();
    }

    private String toName(final String url) {
        final String path = url.startsWith(apiUrl) ? url.substring(apiUrl.length()) : url;
        final int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    private static String trimToNull(final String value) {
        return StringUtil.isBlank(value) ? null : value.trim();
    }

    private static long getNumber(final DataStoreParams paramMap, final String name, final long defaultValue) {
        final String value = trimToNull(paramMap.getAsString(name));
        if (value == null) {
            return defaultValue;
        }
        try {
            final long number = Long.parseLong(value);
            if (number < 0 || number > Integer.MAX_VALUE) {
                throw new DataStoreException(name + " is out of range: " + value);
            }
            return number;
        } catch (final NumberFormatException e) {
            throw new DataStoreException(name + " is not a number: " + value, e);
        }
    }
}
