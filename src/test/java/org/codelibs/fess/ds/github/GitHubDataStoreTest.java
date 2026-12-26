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

import static org.codelibs.fess.ds.github.GitHubMockServer.blob;
import static org.codelibs.fess.ds.github.GitHubMockServer.issue;
import static org.codelibs.fess.ds.github.GitHubMockServer.ok;
import static org.codelibs.fess.ds.github.GitHubMockServer.repo;
import static org.codelibs.fess.ds.github.GitHubMockServer.status;
import static org.codelibs.fess.ds.github.GitHubMockServer.treeEntry;
import static org.codelibs.fess.ds.github.GitHubMockServer.user;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlingInfoHelper;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.opensearch.config.exentity.CrawlingConfig;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.opensearch.config.exentity.FailureUrl;
import org.codelibs.fess.script.ScriptEngineFactory;
import org.codelibs.fess.util.ComponentUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

public class GitHubDataStoreTest extends UnitDsTestCase {

    private static final String ROLE = "role";

    private GitHubMockServer server;

    private GitHubDataStore dataStore;

    private final List<String> failures = new ArrayList<>();

    private final List<Long> sleeps = new ArrayList<>();

    private final TestIndexUpdateCallback callback = new TestIndexUpdateCallback();

    @Override
    public void setUp(final TestInfo testInfo) throws Exception {
        super.setUp(testInfo);
        server = new GitHubMockServer();
        server.start();

        final SystemHelper helper = new SystemHelper();
        ComponentUtil.register(helper, "systemHelper");
        ComponentUtil.register(new PermissionHelper() {
            {
                this.systemHelper = helper;
            }
        }, "permissionHelper");
        final CrawlerStatsHelper crawlerStatsHelper = new CrawlerStatsHelper();
        crawlerStatsHelper.init();
        ComponentUtil.register(crawlerStatsHelper, "crawlerStatsHelper");
        ComponentUtil.register(new CrawlingInfoHelper() {
            @Override
            public Date getDocumentExpires(final CrawlingConfig config) {
                return null;
            }
        }, "crawlingInfoHelper");
        ComponentUtil.register(new FailureUrlService() {
            @Override
            public FailureUrl store(final CrawlingConfig crawlingConfig, final String errorName, final String url, final Throwable e) {
                failures.add(url);
                return null;
            }
        }, FailureUrlService.class.getCanonicalName());
        final ScriptEngineFactory scriptEngineFactory = new ScriptEngineFactory();
        scriptEngineFactory.add("groovy", (template, resultMap) -> {
            if ("boom".equals(template)) {
                throw new IllegalStateException("the script failed");
            }
            Object value = resultMap;
            for (final String part : template.split("\\.")) {
                if (!(value instanceof Map)) {
                    return null;
                }
                value = ((Map<?, ?>) value).get(part);
            }
            return value;
        });
        ComponentUtil.register(scriptEngineFactory, "scriptEngineFactory");

        dataStore = new GitHubDataStore() {
            @Override
            protected GitHubClient createClient(final DataStoreParams paramMap) {
                return new GitHubClient(paramMap) {
                    @Override
                    protected void sleep(final long millis) {
                        sleeps.add(millis);
                    }

                    @Override
                    protected Instant now() {
                        // time passes only while the client sleeps
                        return Instant.now().plusMillis(sleeps.stream().mapToLong(Long::longValue).sum());
                    }
                };
            }
        };
    }

    @Override
    protected void tearDown(final TestInfo testInfo) throws Exception {
        try {
            server.stop();
        } finally {
            super.tearDown(testInfo);
        }
    }

    // ===== helpers =====

    private DataStoreParams params(final String... keyValues) {
        final Map<String, String> map = new LinkedHashMap<>();
        map.put("api_url", server.url());
        map.put("token", "test-token");
        map.put("repositories", "acme/app");
        map.put("user_name", "login");
        for (int i = 0; i < keyValues.length; i += 2) {
            if (keyValues[i + 1] == null) {
                map.remove(keyValues[i]);
            } else {
                map.put(keyValues[i], keyValues[i + 1]);
            }
        }
        final DataStoreParams paramMap = new DataStoreParams();
        map.forEach(paramMap::put);
        return paramMap;
    }

    private List<Map<String, Object>> crawl(final DataStoreParams paramMap) {
        return crawl(paramMap, "github.roles", "Rconfig");
    }

    /** Crawls with a {@code role} script, or without one when it is null, and with a Permissions field. */
    private List<Map<String, Object>> crawl(final DataStoreParams paramMap, final String roleScript, final String... permissions) {
        final Map<String, String> scriptMap = new HashMap<>();
        if (roleScript != null) {
            scriptMap.put(ROLE, roleScript);
        }
        for (final String field : new String[] { "type", "repository", "number", "title", "content", "url", "author", "labels", "state",
                "created", "updated", "path" }) {
            scriptMap.put(field, "github." + field);
        }
        final Map<String, Object> defaultDataMap = new HashMap<>();
        defaultDataMap.put(ROLE, new ArrayList<>(List.of(permissions)));
        dataStore.storeData(new DataConfig(), callback, paramMap, scriptMap, defaultDataMap);
        return callback.getDataMaps();
    }

    private Map<String, Object> doc(final List<Map<String, Object>> docs, final String url) {
        return docs.stream()
                .filter(d -> ("https://github.example.com/" + url).equals(d.get("url")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(url + " is not in " + docs.stream().map(d -> d.get("url")).toList()));
    }

    private static String userRole(final String name) {
        return ComponentUtil.getFessConfig().getRoleSearchUserPrefix() + name;
    }

    private List<String> warnings(final Runnable runnable) {
        final TestLogAppender appender = TestLogAppender.attachTo(GitHubDataStore.class);
        try {
            runnable.run();
            return appender.warnings();
        } finally {
            appender.detach();
        }
    }

    private static long guestWarnings(final List<String> warnings) {
        return warnings.stream().filter(message -> message.contains("guest role")).count();
    }

    private String crawlError(final DataStoreParams paramMap) {
        try {
            crawl(paramMap);
        } catch (final DataStoreException e) {
            final StringBuilder buf = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) {
                buf.append(t.getMessage()).append(' ');
            }
            return buf.toString();
        }
        fail("the crawl must fail, stored " + callback.getDataMaps());
        return null;
    }

    // ===== documents =====

    @Test
    public void test_indexesIssuesPullsCommentsAndFiles() {
        server.repository("acme/app", "private", "Alice");

        final List<Map<String, Object>> docs = crawl(params());

        assertEquals("docs", 3, docs.size());
        final Map<String, Object> first = doc(docs, "acme/app/issues/1");
        assertEquals("issue", first.get("type"));
        assertEquals("first issue", first.get("title"));
        assertEquals("issue body\n\nissue comment", first.get("content"));
        assertEquals("acme/app", first.get("repository"));
        assertEquals("author1", first.get("author"));
        assertEquals(List.of("bug"), first.get("labels"));
        assertEquals(Date.from(java.time.Instant.parse("2026-02-03T04:05:06Z")), first.get("updated"));
        final Map<String, Object> pull = doc(docs, "acme/app/pull/2");
        assertEquals("pull_request", pull.get("type"));
        assertEquals("pull body\n\npull talk\n\nreview remark", pull.get("content"));
        final Map<String, Object> file = doc(docs, "acme/app/blob/main/README.md");
        assertEquals("file", file.get("type"));
        assertEquals("readme acme/app", file.get("content"));
        assertEquals("README.md", file.get("path"));
        assertEquals("README.md", file.get("title"));
        for (final Map<String, Object> d : docs) {
            assertEquals(List.of(userRole("Alice"), "Rconfig"), d.get(ROLE));
        }
    }

    @Test
    public void test_contentParameterSelectsKinds() {
        server.repository("acme/app", "private", "alice");

        final List<Map<String, Object>> docs = crawl(params("content", "pulls"));

        assertEquals(1, docs.size());
        assertEquals("pull_request", docs.get(0).get("type"));
        assertEquals(0, server.count("/repos/acme/app/git/trees/main"));
    }

    @Test
    public void test_filesAreFilteredBySuffixSizeModeAndBinary() {
        server.repository("acme/app", "private", "alice");
        server.json("/repos/acme/app/git/trees/main",
                "{\"truncated\":false,\"tree\":[" + String.join(",", treeEntry("docs", "tree", "040000", "dir", 0),
                        treeEntry("docs/a b.TXT", "blob", "100644", "a", 3), treeEntry("App.java", "blob", "100644", "java", 3),
                        treeEntry("big.md", "blob", "100644", "big", 101), treeEntry("link.md", "blob", "120000", "link", 3),
                        treeEntry("bin.md", "blob", "100644", "bin", 3), treeEntry("sub", "commit", "160000", "sub", 0)) + "]}");
        server.json("/repos/acme/app/git/blobs/a", blob("aaa"));
        server.json("/repos/acme/app/git/blobs/bin", blob("a\u0000b"));

        final List<Map<String, Object>> docs = crawl(params("content", "files", "max_file_size", "100"));

        assertEquals(1, docs.size());
        assertEquals("https://github.example.com/acme/app/blob/main/docs/a%20b.TXT", docs.get(0).get("url"));
    }

    @Test
    public void test_truncatedTreeIsWalkedByDirectory() {
        server.repository("acme/app", "private", "alice");
        server.on("/repos/acme/app/git/trees/main", ok("{\"truncated\":true,\"tree\":[]}"),
                ok("{\"truncated\":false,\"tree\":[" + treeEntry("docs", "tree", "040000", "d1", 0) + "]}"));
        server.json("/repos/acme/app/git/trees/d1",
                "{\"truncated\":false,\"tree\":[" + treeEntry("x.md", "blob", "100644", "readme", 6) + "]}");

        final List<Map<String, Object>> docs = crawl(params("content", "files"));

        assertEquals("docs/x.md", docs.get(0).get("path"));
    }

    @Test
    public void test_emptyRepositoryIsNotAFailure() {
        server.repository("acme/app", "private", "alice");
        server.on("/repos/acme/app/git/trees/main", status(409, Map.of()));

        assertEquals(2, crawl(params()).size());
    }

    @Test
    public void test_disabledIssuesStillIndexPullRequests() {
        server.repository("acme/app", "private", "alice");
        server.json("/repos/acme/app", repo("acme/app", "private", false, false));
        server.on("/repos/acme/app/issues", status(410, Map.of()));
        server.on("/repos/acme/app/issues/comments", status(410, Map.of()));
        server.json("/repos/acme/app/pulls",
                "[" + issue("acme/app", 2, "a change", "pull body", true).replace(",\"pull_request\":{}", "") + "]");

        final List<Map<String, Object>> docs = crawl(params());

        assertEquals(2, docs.size());
        assertEquals("pull_request", doc(docs, "acme/app/pull/2").get("type"));
        assertEquals(0, server.count("/repos/acme/app/issues"));
    }

    // ===== permissions =====

    @Test
    public void test_publicPermissionsApplyToPublicRepositoriesOnly() {
        server.repository("acme/app", "private", "alice");
        server.repository("acme/site", "public", "bob");

        final List<Map<String, Object>> docs = crawl(
                params("repositories", "acme/app,acme/site", "public_permissions", "{role}guest", "default_permissions", "{role}admin"));

        assertEquals(List.of(userRole("alice"), "Radmin", "Rconfig"), doc(docs, "acme/app/issues/1").get(ROLE));
        assertEquals(List.of(userRole("bob"), "Radmin", "Rconfig", "Rguest"), doc(docs, "acme/site/issues/1").get(ROLE));
    }

    @Test
    public void test_internalRepositoryIsNotPublic() {
        server.repository("acme/app", "internal", "alice");

        final List<Map<String, Object>> docs = crawl(params("public_permissions", "{role}guest"));

        assertEquals(List.of(userRole("alice"), "Rconfig"), docs.get(0).get(ROLE));
    }

    @Test
    public void test_noCollaboratorLeavesTheConfiguredPermissions() {
        server.repository("acme/app", "private");

        assertEquals(List.of(), crawl(params(), "github.roles").get(0).get(ROLE));
        callback.getDataMaps().clear();
        assertEquals(List.of("Rconfig"), crawl(params()).get(0).get(ROLE));
    }

    @Test
    public void test_guestAndNoReadCollaboratorsAreLeftOut() {
        server.repository("acme/app", "private", "alice", "guest");
        server.json("/repos/acme/app/collaborators",
                "[" + user("alice") + "," + user("guest") + ",{\"login\":\"carol\",\"permissions\":{\"pull\":false}},{\"login\":null}]");

        assertEquals(List.of(userRole("alice"), "Rconfig"), crawl(params()).get(0).get(ROLE));
    }

    @Test
    public void test_userNameIsRequired() {
        server.repository("acme/app", "private", "alice");

        assertTrue("message", crawlError(params("user_name", null)).contains("user_name is required"));
        assertTrue("message", crawlError(params("user_name", "email")).contains("user_name"));
        assertEquals("nothing requested", 0, server.requests().size());
    }

    @Test
    public void test_guestInDefaultPermissionsIsWarnedAbout() {
        server.repository("acme/app", "private", "alice");

        final List<String> warnings = warnings(() -> assertEquals(List.of(userRole("alice"), "Rguest", "Rconfig"),
                crawl(params("default_permissions", "{role}guest")).get(0).get(ROLE)));

        assertEquals(warnings.toString(), 1, guestWarnings(warnings));
    }

    @Test
    public void test_guestInThePermissionsFieldIsWarnedAboutOncePerCrawl() {
        server.repository("acme/app", "private", "alice");

        final List<String> warnings = warnings(
                () -> assertEquals(List.of(userRole("alice"), "Rguest"), crawl(params(), "github.roles", "Rguest").get(0).get(ROLE)));

        assertEquals(warnings.toString(), 1, guestWarnings(warnings));
    }

    @Test
    public void test_noGuestWarningForPublicPermissionsOrWithoutARoleReference() {
        server.repository("acme/app", "public", "alice");

        final List<String> warnings = warnings(() -> {
            crawl(params("public_permissions", "{role}guest"));
            crawl(params("default_permissions", "{role}guest"), null, "Rguest");
        });

        assertEquals(warnings.toString(), 0, guestWarnings(warnings));
    }

    @Test
    public void test_withoutARoleReferenceOnlyThePermissionsFieldApplies() {
        server.repository("acme/app", "public", "alice");

        final List<Map<String, Object>> docs =
                crawl(params("user_name", null, "default_permissions", "{user}ops", "public_permissions", "{role}guest"), null, "Rconfig");

        assertEquals(3, docs.size());
        for (final Map<String, Object> d : docs) {
            assertEquals(List.of("Rconfig"), d.get(ROLE));
        }
        assertEquals(0, server.count("/repos/acme/app/collaborators"));
        assertEquals(0, server.count("/graphql"));
    }

    @Test
    public void test_thereIsNoSwitchBesideTheScript() {
        server.repository("acme/app", "private", "alice");

        assertEquals(List.of(userRole("alice"), "Rconfig"), crawl(params("permission_sync", "false")).get(0).get(ROLE));
    }

    @Test
    public void test_verifiedEmailNames() {
        server.repository("acme/app", "private", "Alice", "bob");
        server.on("/graphql",
                ok("{\"data\":{\"organization\":{\"membersWithRole\":{\"pageInfo\":{\"hasNextPage\":true,\"endCursor\":\"c1\"},"
                        + "\"nodes\":[{\"login\":\"someone\",\"organizationVerifiedDomainEmails\":[\"other@example.com\"]}]}}}}"),
                ok("{\"data\":{\"organization\":{\"membersWithRole\":{\"pageInfo\":{\"hasNextPage\":false,\"endCursor\":null},"
                        + "\"nodes\":[{\"login\":\"alice\",\"organizationVerifiedDomainEmails\":[\"Alice@Example.com\"]}]}}}}"));

        final List<Map<String, Object>> docs = crawl(params("user_name", "verified_email"));

        assertEquals(List.of(userRole("Alice@Example.com"), "Rconfig"), docs.get(0).get(ROLE));
        assertTrue("cursor", server.requests().stream().anyMatch(r -> r.path().equals("/graphql") && r.body().contains("c1")));
    }

    @Test
    public void test_samlNamesKeepTheWholeNameId() {
        server.repository("acme/app", "private", "alice", "bob");
        server.json("/graphql",
                "{\"data\":{\"organization\":{\"samlIdentityProvider\":{\"externalIdentities\":{\"pageInfo\":{\"hasNextPage\":false},"
                        + "\"nodes\":[{\"user\":{\"login\":\"Alice\"},\"samlIdentity\":{\"nameId\":\"CORP\\\\Alice\"}},"
                        + "{\"user\":null,\"samlIdentity\":{\"nameId\":\"gone\"}}]}}}}}");

        final List<Map<String, Object>> docs = crawl(params("user_name", "saml"));

        assertEquals(List.of(userRole("CORP\\Alice"), "Rconfig"), docs.get(0).get(ROLE));
    }

    @Test
    public void test_samlWithoutIdentityProviderFails() {
        server.repository("acme/app", "private", "alice");
        server.json("/graphql", "{\"data\":{\"organization\":{\"samlIdentityProvider\":null}}}");

        assertTrue("message", crawlError(params("user_name", "saml")).contains("SAML"));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_graphqlErrorFails() {
        server.repository("acme/app", "private", "alice");
        server.json("/graphql", "{\"data\":{\"organization\":null},\"errors\":[{\"type\":\"NOT_FOUND\",\"message\":\"no org\"}]}");

        crawlError(params("user_name", "verified_email"));
        assertEquals(0, callback.size());
    }

    // ===== failures =====

    @Test
    public void test_permissionFailureFailsTheCrawlButReadsTheOtherRepositories() {
        server.repository("acme/app", "private", "alice");
        server.repository("acme/site", "private", "bob");
        server.on("/repos/acme/app/collaborators", status(403, Map.of()));

        final String message = crawlError(params("repositories", "acme/app,acme/site"));

        assertTrue(message, message.contains("acme/app"));
        assertEquals("only acme/site", 3, callback.size());
        assertTrue("acme/site", callback.getDataMaps().stream().allMatch(d -> "acme/site".equals(d.get("repository"))));
        assertEquals(List.of("https://github.example.com/acme/app"), failures);
        assertEquals("no retry of a plain 403", 1, server.count("/repos/acme/app/collaborators"));
    }

    @Test
    public void test_listingFailuresFailTheCrawl() {
        for (final String path : new String[] { "/issues", "/issues/comments", "/pulls/comments", "/git/trees/main",
                "/git/blobs/readme" }) {
            server.repository("acme/app", "private", "alice");
            server.on("/repos/acme/app" + path, status(404, Map.of()));
            assertTrue(path, crawlError(params()).contains("404"));
        }
    }

    @Test
    public void test_unknownRepositoryAndRedirectFail() {
        crawlError(params());
        server.on("/repos/acme/app", new GitHubMockServer.Response(301, "{}", Map.of("Location", server.url() + "/repos/acme/new")));
        server.json("/repos/acme/new", repo("acme/new", "private", true, false));

        assertTrue("301", crawlError(params()).contains("301"));
        assertEquals("not followed", 0, server.count("/repos/acme/new"));
    }

    @Test
    public void test_zeroRepositoriesInAListingFails() {
        server.json("/user/repos", "[]");
        server.json("/installation/repositories", "{\"total_count\":0,\"repositories\":[]}");

        assertTrue("message", crawlError(params("repositories", null)).contains("no repository"));
    }

    @Test
    public void test_listedRepositoriesSkipArchivedOnes() {
        server.repository("acme/app", "private", "alice");
        server.repository("acme/old", "private", "alice");
        server.json("/user/repos", "[" + repo("acme/app", "private", true, false) + "," + repo("acme/old", "private", true, true) + "]");

        assertEquals(3, crawl(params("repositories", null)).size());
    }

    @Test
    public void test_stopFailsTheCrawl() {
        server.repository("acme/app", "private", "alice");
        final TestIndexUpdateCallback stopping = new TestIndexUpdateCallback() {
            @Override
            public void store(final DataStoreParams paramMap, final Map<String, Object> dataMap) {
                super.store(paramMap, dataMap);
                dataStore.stop();
            }
        };
        final Map<String, String> scriptMap = new HashMap<>();
        scriptMap.put("url", "github.url");

        try {
            dataStore.storeData(new DataConfig(), stopping, params(), scriptMap, new HashMap<>());
            fail("stop must fail the crawl");
        } catch (final DataStoreException e) {
            assertEquals(1, stopping.size());
        }
    }

    // ===== HTTP =====

    @Test
    public void test_followsNextLinksOfTheSameOrigin() {
        server.repository("acme/app", "private", "alice");
        server.on("/repos/acme/app/issues", new GitHubMockServer.Response(200, "[" + issue("acme/app", 1, "one", "b", false) + "]",
                Map.of("Link", "<" + server.url() + "/repos/acme/app/issues?page=2>; rel=\"next\"")));
        server.json("/repos/acme/app/issues?page=2", "[" + issue("acme/app", 3, "three", "b", false) + "]");

        final List<Map<String, Object>> docs = crawl(params("content", "issues"));

        assertEquals(2, docs.size());
    }

    @Test
    public void test_doesNotSendTheTokenToAnotherOrigin() throws Exception {
        final GitHubMockServer other = new GitHubMockServer();
        other.start();
        try {
            server.repository("acme/app", "private", "alice");
            server.on("/repos/acme/app/issues",
                    new GitHubMockServer.Response(200, "[]", Map.of("Link", "<" + other.url() + "/x?page=2>; rel=\"next\"")));

            crawlError(params("content", "issues"));

            assertEquals(0, other.requests().size());
        } finally {
            other.stop();
        }
    }

    @Test
    public void test_waitsForTheRateLimitAndRetries() {
        server.repository("acme/app", "private", "alice");
        final long reset = System.currentTimeMillis() / 1000 + 100;
        server.on("/repos/acme/app/collaborators",
                status(403, Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset", Long.toString(reset))),
                status(429, Map.of("Retry-After", "7")), status(502, Map.of()), ok("[" + user("alice") + "]"));

        final List<Map<String, Object>> docs = crawl(params());

        assertEquals(List.of(userRole("alice"), "Rconfig"), docs.get(0).get(ROLE));
        assertEquals(3, sleeps.size());
        assertTrue("until reset: " + sleeps, sleeps.get(0) > 90_000L && sleeps.get(0) <= 102_000L);
        assertEquals(7000L, sleeps.get(1).longValue());
    }

    @Test
    public void test_aScriptFailureFailsTheCrawl() {
        server.repository("acme/app", "private", "alice");
        try {
            dataStore.storeData(new DataConfig(), callback, params(), Map.of("url", "boom"), new HashMap<>());
        } catch (final DataStoreException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("could not be indexed"));
            return;
        }
        fail("the crawl must fail");
    }

    /** A document which could not be indexed must not let Fess remove its previous copy. */
    @Test
    public void test_documentWhichCannotBeIndexedFailsTheCrawl() {
        server.repository("acme/app", "private", "alice");
        callback.failWith(new IllegalStateException("bulk rejected"));

        assertTrue("message", crawlError(params()).contains("could not be indexed"));
        assertEquals("every document is still tried: " + failures, 3, failures.size());
    }

    @Test
    public void test_installationTokenExpiringDuringARateLimitWaitIsRenewed() throws Exception {
        final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        final String label = "PRIVATE KEY";
        final String key = "-----BEGIN " + label + "-----\\n"
                + Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded()) + "\\n-----END " + label
                + "-----";
        server.repository("acme/app", "private", "alice");
        server.on("/app/installations/42/access_tokens",
                new GitHubMockServer.Response(201, "{\"token\":\"first\",\"expires_at\":\"" + Instant.now().plusSeconds(1800) + "\"}",
                        Map.of()),
                new GitHubMockServer.Response(201, "{\"token\":\"second\",\"expires_at\":\"2999-01-01T00:00:00Z\"}", Map.of()));
        server.on("/repos/acme/app/collaborators", status(429, Map.of("Retry-After", "3600")), ok("[" + user("alice") + "]"));

        crawl(params("token", null, "app_id", "7", "installation_id", "42", "private_key", key, "content", "issues"));

        final List<String> authorizations = server.requests()
                .stream()
                .filter(request -> request.toString().contains("/collaborators"))
                .map(GitHubMockServer.Request::authorization)
                .toList();
        assertEquals(List.of("Bearer first", "Bearer second"), authorizations);
    }

    @Test
    public void test_rateLimitBeyondTheBudgetFails() {
        server.repository("acme/app", "private", "alice");
        server.on("/repos/acme/app/collaborators", status(429, Map.of("Retry-After", "60")));

        assertTrue("message", crawlError(params("max_rate_limit_wait", "150")).contains("rate limit"));
        assertEquals(2, sleeps.size());
    }

    @Test
    public void test_serverErrorsAreRetriedThenFail() {
        server.repository("acme/app", "private", "alice");
        server.on("/repos/acme/app/collaborators", status(500, Map.of()));

        assertTrue("message", crawlError(params()).contains("500"));
        assertEquals(4, server.count("/repos/acme/app/collaborators"));
    }

    @Test
    public void test_secretsAreNotVisibleToScripts() {
        server.repository("acme/app", "private", "alice");
        final Map<String, String> scriptMap = new HashMap<>();
        scriptMap.put("a", "token");
        scriptMap.put("b", "private_key");

        dataStore.storeData(new DataConfig(), callback, params("private_key", "secret"), scriptMap, new HashMap<>());

        assertNull("token", callback.getDataMaps().get(0).get("a"));
        assertNull("private_key", callback.getDataMaps().get(0).get("b"));
    }

    // ===== GitHub App =====

    @Test
    public void test_appAuthSignsAJwtAndRenewsTheInstallationToken() throws Exception {
        final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        final KeyPair pair = generator.generateKeyPair();
        final byte[] pkcs8 = pair.getPrivate().getEncoded();
        // the PKCS#1 key is what follows the version and algorithm identifier of the PKCS#8 one
        final byte[] pkcs1 = java.util.Arrays.copyOfRange(pkcs8, 26, pkcs8.length);
        for (final String[] pem : new String[][] { { "PRIVATE KEY", Base64.getEncoder().encodeToString(pkcs8) },
                { "RSA PRIVATE KEY", Base64.getEncoder().encodeToString(pkcs1) } }) {
            server.repository("acme/app", "private", "alice");
            server.on("/app/installations/42/access_tokens",
                    new GitHubMockServer.Response(201, "{\"token\":\"first\",\"expires_at\":\"2000-01-01T00:00:00Z\"}", Map.of()),
                    new GitHubMockServer.Response(201, "{\"token\":\"second\",\"expires_at\":\"2999-01-01T00:00:00Z\"}", Map.of()));
            final int before = server.requests().size();
            final String key = "-----BEGIN " + pem[0] + "-----\\n" + pem[1] + "\\n-----END " + pem[0] + "-----\\n";

            crawl(params("token", null, "app_id", "7", "installation_id", "42", "private_key", key, "content", "issues"));

            final List<GitHubMockServer.Request> requests = server.requests().subList(before, server.requests().size());
            final String[] jwt = requests.get(0).authorization().substring("Bearer ".length()).split("\\.");
            final Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(pair.getPublic());
            verifier.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
            assertTrue("signature", verifier.verify(Base64.getUrlDecoder().decode(jwt[2])));
            assertTrue("issuer", new String(Base64.getUrlDecoder().decode(jwt[1]), StandardCharsets.UTF_8).contains("\"iss\":\"7\""));
            assertEquals("Bearer first", requests.get(1).authorization());
            assertEquals("Bearer second", requests.get(requests.size() - 1).authorization());
        }
    }

    @Test
    public void test_missingOrBrokenCredentialsFail() {
        assertTrue("none", crawlError(params("token", null)).contains("token"));
        assertTrue("key",
                crawlError(params("token", null, "app_id", "7", "installation_id", "42", "private_key", "junk")).contains("private_key"));
    }

    // ===== keep_expires_docs =====

    private String keepExpiresDocs(final String handlerParameter, final String handlerScript) {
        final DataConfig dataConfig = new DataConfig();
        dataConfig.setHandlerParameter(handlerParameter);
        dataConfig.setHandlerScript(handlerScript);
        dataConfig.setBoost(1.0f);
        final GitHubDataStore store = new GitHubDataStore() {
            @Override
            protected void storeData(final DataConfig config, final org.codelibs.fess.ds.callback.IndexUpdateCallback callback,
                    final DataStoreParams paramMap, final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
                // only the parameters are of interest
            }
        };
        final DataStoreParams initParamMap = new DataStoreParams();
        store.store(dataConfig, callback, initParamMap);
        return initParamMap.getAsString("keep_expires_docs");
    }

    @Test
    public void test_keepExpiresDocsFollowsTheRoleReference() {
        assertEquals("false", keepExpiresDocs("user_name=login", "role=github.roles"));
        assertEquals("true", keepExpiresDocs("keep_expires_docs=true", "role=github.roles"));
        assertNull("no reference", keepExpiresDocs("user_name=login", "url=github.url"));
        assertNull("no script", keepExpiresDocs("user_name=login", ""));
    }
}
