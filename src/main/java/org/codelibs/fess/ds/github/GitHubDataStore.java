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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.core.lang.StringUtil;
import org.codelibs.fess.Constants;
import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.crawler.exception.CrawlingAccessException;
import org.codelibs.fess.ds.AbstractDataStore;
import org.codelibs.fess.ds.callback.IndexUpdateCallback;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreCrawlingException;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsAction;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsKeyObject;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Indexes the issues, pull requests and text files of GitHub repositories. The users who may read a
 * repository are offered to the crawl script as {@code github.roles}.
 *
 * <p>
 * Every run is a full crawl. When anything cannot be listed, {@code storeData} throws, so Fess keeps
 * the documents of the previous crawls instead of removing what was not read.
 * </p>
 */
public class GitHubDataStore extends AbstractDataStore {

    private static final Logger logger = LogManager.getLogger(GitHubDataStore.class);

    /** Comma-separated {@code owner/name} repositories; empty means every accessible one. */
    protected static final String REPOSITORIES_PARAM = "repositories";
    /** Whether listed archived repositories are crawled. */
    protected static final String INCLUDE_ARCHIVED_PARAM = "include_archived";
    /** Which of {@code issues}, {@code pulls} and {@code files} are indexed. */
    protected static final String CONTENT_PARAM = "content";
    /** Suffixes of the files which are indexed. */
    protected static final String FILE_SUFFIXES_PARAM = "file_suffixes";
    /** Maximum size of an indexed file in bytes. */
    protected static final String MAX_FILE_SIZE_PARAM = "max_file_size";
    /** What a user of Fess is called: {@code login}, {@code verified_email} or {@code saml}. */
    protected static final String USER_NAME_PARAM = "user_name";
    /** Permissions added to every document. */
    protected static final String DEFAULT_PERMISSIONS_PARAM = "default_permissions";
    /** Permissions added to the documents of public repositories. */
    protected static final String PUBLIC_PERMISSIONS_PARAM = "public_permissions";

    private static final String KEEP_EXPIRES_DOCS_PARAM = "keep_expires_docs";

    private static final String REPOSITORY_URL_FIELD = "html_url";

    /** The script value which holds the roles; the readers are looked up only when a script refers to it. */
    private static final String ROLES_VALUE = "github.roles";

    private static final Set<String> SECRET_PARAMS = Set.of(GitHubClient.TOKEN_PARAM, GitHubClient.PRIVATE_KEY_PARAM);

    private static final String TYPE_ISSUE = "issue";
    private static final String TYPE_PULL = "pull_request";
    private static final String TYPE_FILE = "file";

    /**
     * Default constructor.
     */
    public GitHubDataStore() {
        super();
    }

    @Override
    protected String getName() {
        return this.getClass().getSimpleName();
    }

    @Override
    public void store(final DataConfig config, final IndexUpdateCallback callback, final DataStoreParams initParamMap) {
        // The roles are part of the document ID, so a revoked user would keep the old documents until they expire.
        if (usesRoles(config.getHandlerScriptMap()) && !config.getHandlerParameterMap().containsKey(KEEP_EXPIRES_DOCS_PARAM)) {
            initParamMap.put(KEEP_EXPIRES_DOCS_PARAM, Constants.FALSE);
        }
        super.store(config, callback, initParamMap);
    }

    /** The settings of one crawl. */
    private record Settings(boolean issues, boolean pulls, boolean files, List<String> suffixes, long maxFileSize, boolean includeArchived,
            boolean useRoles, RepositoryReaders.UserName userName, List<String> defaultRoles, List<String> publicRoles,
            List<String> repositories) {
    }

    /** What storing a document needs. */
    private record Crawl(DataConfig dataConfig, IndexUpdateCallback callback, DataStoreParams paramMap, Map<String, String> scriptMap,
            Map<String, Object> defaultDataMap, GitHubClient client, Settings settings, RepositoryReaders readers, List<String> unindexed) {
    }

    @Override
    protected void storeData(final DataConfig dataConfig, final IndexUpdateCallback callback, final DataStoreParams paramMap,
            final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
        final Settings settings = readSettings(paramMap, usesRoles(scriptMap));
        if (settings.useRoles()) {
            warnIfGuestRoles(settings, defaultDataMap);
        }
        final GitHubClient client = createClient(paramMap);
        client.setAlive(() -> alive);
        final Crawl crawl = new Crawl(dataConfig, callback, paramMap, scriptMap, defaultDataMap, client, settings,
                settings.useRoles() ? new RepositoryReaders(client, settings.userName()) : null, new ArrayList<>());

        final List<JsonNode> listed = settings.repositories().isEmpty() ? listRepositories(client, settings) : null;
        final List<String> names = listed == null ? settings.repositories()
                : listed.stream().map(repository -> repository.path("full_name").asText()).toList();
        final List<String> failed = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            checkAlive();
            final String name = names.get(i);
            JsonNode repository = listed == null ? null : listed.get(i);
            try {
                if (repository == null) {
                    repository = client.get("/repos/" + name);
                }
                crawlRepository(crawl, repository);
            } catch (final DataStoreException e) {
                checkAlive();
                logger.warn("Failed to crawl the GitHub repository {}.", name, e);
                final String url =
                        repository == null ? client.getApiUrl() + "/repos/" + name : repository.path(REPOSITORY_URL_FIELD).asText(name);
                ComponentUtil.getComponent(FailureUrlService.class).store(dataConfig, e.getClass().getCanonicalName(), url, e);
                failed.add(name + " (" + e.getMessage() + ")");
            }
        }
        if (!failed.isEmpty()) {
            // returning normally would let Fess remove the documents which were not read
            throw new DataStoreException("Failed to crawl " + String.join(", ", failed));
        }
        if (!crawl.unindexed().isEmpty()) {
            // and their previous copies with them
            throw new DataStoreException(
                    crawl.unindexed().size() + " documents could not be indexed, for example " + crawl.unindexed().get(0));
        }
    }

    /**
     * Creates the GitHub client.
     *
     * @param paramMap the parameters
     * @return the client
     */
    protected GitHubClient createClient(final DataStoreParams paramMap) {
        return new GitHubClient(paramMap);
    }

    private static boolean usesRoles(final Map<String, String> scriptMap) {
        return scriptMap.values().stream().anyMatch(value -> value != null && value.contains(ROLES_VALUE));
    }

    private static void warnIfGuestRoles(final Settings settings, final Map<String, Object> defaultDataMap) {
        final Set<String> guestRoles = new LinkedHashSet<>(settings.defaultRoles());
        guestRoles.addAll(getConfigRoles(defaultDataMap));
        guestRoles.retainAll(ComponentUtil.getFessConfig().getSearchGuestRoleList());
        if (!guestRoles.isEmpty()) {
            logger.warn("{} holds the guest role(s) {}, so anonymous searches find every document. Remove "
                    + "{role}guest from the Permissions of the crawl config (and from {}) to restrict the documents to the readers "
                    + "of their repository.", ROLES_VALUE, guestRoles, DEFAULT_PERMISSIONS_PARAM);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> getConfigRoles(final Map<String, Object> defaultDataMap) {
        return defaultDataMap.get(ComponentUtil.getFessConfig().getIndexFieldRole()) instanceof final List<?> roles ? (List<String>) roles
                : List.of();
    }

    private void checkAlive() {
        if (!alive) {
            throw new DataStoreException("The GitHub crawl was stopped.");
        }
    }

    private List<JsonNode> listRepositories(final GitHubClient client, final Settings settings) {
        final List<JsonNode> repositories = new ArrayList<>();
        if (client.isAppAuthentication()) {
            client.forEach("/installation/repositories", "repositories", repositories::add);
        } else {
            client.forEach("/user/repos", null, repositories::add);
        }
        if (repositories.isEmpty()) {
            throw new DataStoreException("GitHub lists no repository for these credentials.");
        }
        return repositories.stream()
                .filter(repository -> !repository.path("disabled").asBoolean(false))
                .filter(repository -> settings.includeArchived() || !repository.path("archived").asBoolean(false))
                .toList();
    }

    private void crawlRepository(final Crawl crawl, final JsonNode repository) {
        final String owner = repository.path("owner").path("login").asText();
        final String name = repository.path("name").asText();
        final String path = "/repos/" + owner + "/" + name;
        // first, so that no document is stored when the readers are unknown
        final List<String> roles = crawl.settings().useRoles() ? getRoles(crawl, repository, owner, name) : List.of();
        logger.info("Crawling the GitHub repository {}/{}.", owner, name);
        if (crawl.settings().issues() || crawl.settings().pulls()) {
            crawlIssues(crawl, repository, path, roles);
        }
        if (crawl.settings().files()) {
            crawlFiles(crawl, repository, path, roles);
        }
    }

    private List<String> getRoles(final Crawl crawl, final JsonNode repository, final String owner, final String name) {
        final Settings settings = crawl.settings();
        final Set<String> roles = new LinkedHashSet<>(crawl.readers().getRoles(owner, name));
        roles.addAll(settings.defaultRoles());
        roles.addAll(getConfigRoles(crawl.defaultDataMap()));
        // "internal" repositories are visible to a whole enterprise, not to everyone
        final boolean isPublic =
                !repository.path("private").asBoolean(true) && "public".equals(repository.path("visibility").asText("public"));
        if (isPublic) {
            roles.addAll(settings.publicRoles());
        }
        return List.copyOf(roles);
    }

    private void crawlIssues(final Crawl crawl, final JsonNode repository, final String path, final List<String> roles) {
        final Settings settings = crawl.settings();
        final boolean hasIssues = repository.path("has_issues").asBoolean(true);
        if (!hasIssues && !settings.pulls()) {
            return;
        }
        final Map<String, List<String>> comments = new HashMap<>();
        try {
            crawl.client().forEach(path + "/issues/comments", null, comment -> addComment(comments, comment.path("issue_url"), comment));
        } catch (final GitHubApiException e) {
            // 410: issues are disabled
            if (hasIssues || e.getStatus() != 410) {
                throw e;
            }
        }
        if (settings.pulls()) {
            crawl.client()
                    .forEach(path + "/pulls/comments", null, comment -> addComment(comments, comment.path("pull_request_url"), comment));
        }
        // the issue listing holds the pull requests too, but is not available when issues are disabled
        final String listing = path + (hasIssues ? "/issues" : "/pulls") + "?state=all";
        crawl.client().forEach(listing, null, item -> {
            checkAlive();
            final boolean pull = !hasIssues || item.has("pull_request");
            if (pull ? settings.pulls() : settings.issues()) {
                storeIssue(crawl, repository, item, pull, comments.getOrDefault(item.path("number").asText(), List.of()), roles);
            }
        });
    }

    private static void addComment(final Map<String, List<String>> comments, final JsonNode parentUrl, final JsonNode comment) {
        final String url = parentUrl.asText("");
        final String body = comment.path("body").asText("");
        if (!body.isBlank()) {
            comments.computeIfAbsent(url.substring(url.lastIndexOf('/') + 1), key -> new ArrayList<>()).add(body);
        }
    }

    private void storeIssue(final Crawl crawl, final JsonNode repository, final JsonNode item, final boolean pull,
            final List<String> comments, final List<String> roles) {
        final List<String> sections = new ArrayList<>();
        sections.add(item.path("body").asText(""));
        sections.addAll(comments);
        final List<String> labels = new ArrayList<>();
        item.path("labels").forEach(label -> labels.add(label.path("name").asText()));
        final Map<String, Object> fields = newFields(repository, pull ? TYPE_PULL : TYPE_ISSUE, item.path(REPOSITORY_URL_FIELD).asText());
        fields.put("number", item.path("number").asInt());
        fields.put("title", item.path("title").asText(""));
        fields.put("content", sections.stream().filter(section -> !section.isBlank()).collect(Collectors.joining("\n\n")));
        fields.put("author", item.path("user").path("login").asText(""));
        fields.put("labels", labels);
        fields.put("state", item.path("state").asText(""));
        fields.put("created", toDate(item.path("created_at").asText(null)));
        fields.put("updated", toDate(item.path("updated_at").asText(null)));
        store(crawl, fields, roles);
    }

    private void crawlFiles(final Crawl crawl, final JsonNode repository, final String path, final List<String> roles) {
        final String branch = repository.path("default_branch").asText("main");
        final JsonNode tree;
        try {
            tree = crawl.client().get(path + "/git/trees/" + encode(branch) + "?recursive=1");
        } catch (final GitHubApiException e) {
            // an empty repository
            if (e.getStatus() == 409) {
                return;
            }
            throw e;
        }
        if (tree.path("truncated").asBoolean(false)) {
            // too big for one response, so read it directory by directory
            crawlDirectory(crawl, repository, path, encode(branch), "", roles);
        } else {
            for (final JsonNode entry : tree.path("tree")) {
                crawlFile(crawl, repository, path, entry, entry.path("path").asText(), roles);
            }
        }
    }

    private void crawlDirectory(final Crawl crawl, final JsonNode repository, final String path, final String sha, final String directory,
            final List<String> roles) {
        final JsonNode tree = crawl.client().get(path + "/git/trees/" + sha);
        if (tree.path("truncated").asBoolean(false)) {
            throw new DataStoreException("GitHub cannot list all of the directory /" + directory);
        }
        for (final JsonNode entry : tree.path("tree")) {
            final String file = directory + entry.path("path").asText();
            if ("tree".equals(entry.path("type").asText())) {
                crawlDirectory(crawl, repository, path, entry.path("sha").asText(), file + "/", roles);
            } else {
                crawlFile(crawl, repository, path, entry, file, roles);
            }
        }
    }

    private void crawlFile(final Crawl crawl, final JsonNode repository, final String path, final JsonNode entry, final String file,
            final List<String> roles) {
        final String lower = file.toLowerCase(Locale.ROOT);
        // 120000 is a symbolic link, whose content is only the path it points to
        if (!"blob".equals(entry.path("type").asText()) || "120000".equals(entry.path("mode").asText())
                || crawl.settings().suffixes().stream().noneMatch(lower::endsWith)) {
            return;
        }
        checkAlive();
        if (entry.path("size").asLong() > crawl.settings().maxFileSize()) {
            logger.info("Skipping {}/{}: larger than {}.", repository.path("full_name").asText(), file, MAX_FILE_SIZE_PARAM);
            return;
        }
        final JsonNode blob = crawl.client().get(path + "/git/blobs/" + entry.path("sha").asText());
        final String content = new String(Base64.getMimeDecoder().decode(blob.path("content").asText()), StandardCharsets.UTF_8);
        if (content.indexOf('\0') >= 0) {
            logger.info("Skipping {}/{}: not a text file.", repository.path("full_name").asText(), file);
            return;
        }
        final String url = repository.path(REPOSITORY_URL_FIELD).asText() + "/blob/"
                + encodePath(repository.path("default_branch").asText("main")) + "/" + encodePath(file);
        final Map<String, Object> fields = newFields(repository, TYPE_FILE, url);
        fields.put("title", file);
        fields.put("path", file);
        fields.put("content", content);
        store(crawl, fields, roles);
    }

    private static Map<String, Object> newFields(final JsonNode repository, final String type, final String url) {
        final Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("type", type);
        fields.put("repository", repository.path("full_name").asText());
        fields.put("url", url);
        return fields;
    }

    private void store(final Crawl crawl, final Map<String, Object> fields, final List<String> roles) {
        final CrawlerStatsHelper crawlerStatsHelper = ComponentUtil.getCrawlerStatsHelper();
        final String url = (String) fields.get("url");
        final StatsKeyObject statsKey = new StatsKeyObject(url);
        final Map<String, Object> dataMap = new HashMap<>(crawl.defaultDataMap());
        try {
            crawlerStatsHelper.begin(statsKey);
            if (crawl.settings().useRoles()) {
                fields.put("roles", new ArrayList<>(roles));
            }
            final Map<String, Object> resultMap = new LinkedHashMap<>(crawl.paramMap().asMap());
            SECRET_PARAMS.forEach(name -> resultMap.computeIfPresent(name, (k, v) -> null));
            resultMap.put("github", fields);
            crawlerStatsHelper.record(statsKey, StatsAction.PREPARED);

            final String scriptType = getScriptType(crawl.paramMap());
            for (final Map.Entry<String, String> entry : crawl.scriptMap().entrySet()) {
                final Object value = convertValue(scriptType, entry.getValue(), resultMap);
                if (value != null) {
                    dataMap.put(entry.getKey(), value);
                }
            }
            crawlerStatsHelper.record(statsKey, StatsAction.EVALUATED);
            crawl.callback().store(crawl.paramMap(), dataMap);
            crawlerStatsHelper.record(statsKey, StatsAction.FINISHED);
        } catch (final CrawlingAccessException e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            final Throwable cause = e instanceof DataStoreCrawlingException && e.getCause() != null ? e.getCause() : e;
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), cause.getClass().getCanonicalName(), url, cause);
            crawlerStatsHelper.record(statsKey, StatsAction.ACCESS_EXCEPTION);
        } catch (final DataStoreException e) {
            throw e;
        } catch (final Exception e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), e.getClass().getCanonicalName(), url, e);
            crawlerStatsHelper.record(statsKey, StatsAction.EXCEPTION);
        } finally {
            crawlerStatsHelper.done(statsKey);
        }
        final long readInterval = getReadInterval(crawl.paramMap());
        if (readInterval > 0) {
            sleep(readInterval);
        }
    }

    private Settings readSettings(final DataStoreParams paramMap, final boolean useRoles) {
        final List<String> content = split(paramMap.getAsString(CONTENT_PARAM, "issues,pulls,files"));
        if (content.isEmpty() || !List.of("issues", "pulls", "files").containsAll(content)) {
            throw new DataStoreException(CONTENT_PARAM + " accepts issues, pulls and files.");
        }
        final List<String> repositories = split(paramMap.getAsString(REPOSITORIES_PARAM));
        for (final String repository : repositories) {
            if (!repository.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") || repository.contains("..") || repository.endsWith("/.")) {
                throw new DataStoreException(REPOSITORIES_PARAM + " takes owner/name entries: " + repository);
            }
        }
        RepositoryReaders.UserName userName = null;
        if (useRoles) {
            final String value = paramMap.getAsString(USER_NAME_PARAM, StringUtil.EMPTY).trim();
            if (value.isEmpty()) {
                throw new DataStoreException(USER_NAME_PARAM + " is required when a script uses " + ROLES_VALUE
                        + ": login, verified_email or saml, whichever names your Fess users.");
            }
            userName = Arrays.stream(RepositoryReaders.UserName.values())
                    .filter(v -> v.name().equalsIgnoreCase(value))
                    .findFirst()
                    .orElseThrow(() -> new DataStoreException(USER_NAME_PARAM + " must be login, verified_email or saml: " + value));
        }
        final String maxFileSize = paramMap.getAsString(MAX_FILE_SIZE_PARAM, "10485760").trim();
        if (!maxFileSize.matches("\\d{1,18}")) {
            throw new DataStoreException(MAX_FILE_SIZE_PARAM + " is not a number: " + maxFileSize);
        }
        return new Settings(content.contains("issues"), content.contains("pulls"), content.contains("files"),
                split(paramMap.getAsString(FILE_SUFFIXES_PARAM, ".md,.txt,.rst,.adoc")).stream()
                        .map(suffix -> suffix.toLowerCase(Locale.ROOT))
                        .toList(),
                Long.parseLong(maxFileSize), Constants.TRUE.equalsIgnoreCase(paramMap.getAsString(INCLUDE_ARCHIVED_PARAM, Constants.FALSE)),
                useRoles, userName, toRoles(paramMap, DEFAULT_PERMISSIONS_PARAM), toRoles(paramMap, PUBLIC_PERMISSIONS_PARAM),
                repositories);
    }

    private static List<String> toRoles(final DataStoreParams paramMap, final String name) {
        final PermissionHelper permissionHelper = ComponentUtil.getPermissionHelper();
        return split(paramMap.getAsString(name)).stream().map(permission -> {
            final String role = permissionHelper.encode(permission);
            if (StringUtil.isBlank(role)) {
                throw new DataStoreException(name + " has an entry which is not a permission: " + permission);
            }
            return role;
        }).toList();
    }

    private static List<String> split(final String value) {
        if (StringUtil.isBlank(value)) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(StringUtil::isNotBlank).distinct().toList();
    }

    private static Date toDate(final String value) {
        if (value == null) {
            return null;
        }
        try {
            return Date.from(Instant.parse(value));
        } catch (final DateTimeParseException e) {
            logger.debug("Not a timestamp: {}", value, e);
            return null;
        }
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodePath(final String path) {
        return Arrays.stream(path.split("/")).map(GitHubDataStore::encode).collect(Collectors.joining("/"));
    }
}
