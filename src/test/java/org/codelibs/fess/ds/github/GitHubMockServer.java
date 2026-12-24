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

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;

/**
 * A local HTTP server standing in for the GitHub API. A route is a path, plus {@code ?page=N} for
 * later pages. Each route answers its queued responses in order and repeats the last one.
 */
public class GitHubMockServer {

    /** One canned response. */
    public record Response(int status, String body, Map<String, String> headers) {
    }

    /** One received request. */
    public record Request(String method, String path, String query, String authorization, String body) {
    }

    private final Map<String, Deque<Response>> routes = new HashMap<>();

    private final List<Request> requests = new ArrayList<>();

    private HttpServer server;

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            final String path = exchange.getRequestURI().getRawPath();
            final String query = exchange.getRequestURI().getRawQuery();
            final String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            final Response response;
            synchronized (this) {
                requests.add(new Request(exchange.getRequestMethod(), path, query, exchange.getRequestHeaders().getFirst("Authorization"),
                        body));
                String key = path;
                if (query != null) {
                    for (final String param : query.split("&")) {
                        if (param.startsWith("page=") && !"page=1".equals(param)) {
                            key = path + "?" + param;
                        }
                    }
                }
                final Deque<Response> queue = routes.get(key);
                if (queue == null) {
                    response = new Response(404, "{\"message\":\"Not Found\"}", Map.of());
                } else {
                    response = queue.size() > 1 ? queue.poll() : queue.peek();
                }
            }
            response.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            final byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.status(), bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Replaces the responses of a route. */
    public synchronized void on(final String route, final Response... responses) {
        routes.put(route, new ArrayDeque<>(List.of(responses)));
    }

    public void json(final String route, final String body) {
        on(route, ok(body));
    }

    public static Response ok(final String body) {
        return new Response(200, body, Map.of());
    }

    public static Response status(final int status, final Map<String, String> headers) {
        return new Response(status, "{\"message\":\"status " + status + "\"}", headers);
    }

    public synchronized List<Request> requests() {
        return new ArrayList<>(requests);
    }

    public int count(final String path) {
        return (int) requests().stream().filter(r -> r.path().equals(path)).count();
    }

    // ===== GitHub shaped JSON =====

    public static String repo(final String fullName, final String visibility, final boolean hasIssues, final boolean archived) {
        final String[] parts = fullName.split("/");
        return "{\"full_name\":\"" + fullName + "\",\"name\":\"" + parts[1] + "\",\"owner\":{\"login\":\"" + parts[0] + "\"},\"private\":"
                + !"public".equals(visibility) + ",\"visibility\":\"" + visibility + "\",\"has_issues\":" + hasIssues + ",\"archived\":"
                + archived + ",\"default_branch\":\"main\",\"html_url\":\"https://github.example.com/" + fullName + "\"}";
    }

    public static String user(final String login) {
        return "{\"login\":\"" + login + "\",\"permissions\":{\"pull\":true}}";
    }

    public static String issue(final String fullName, final int number, final String title, final String body, final boolean pull) {
        return "{\"number\":" + number + ",\"title\":\"" + title + "\",\"body\":\"" + body + "\",\"state\":\"open\",\"html_url\":"
                + "\"https://github.example.com/" + fullName + (pull ? "/pull/" : "/issues/") + number
                + "\",\"user\":{\"login\":\"author1\"},\"labels\":[{\"name\":\"bug\"}],\"created_at\":\"2026-01-02T03:04:05Z\","
                + "\"updated_at\":\"2026-02-03T04:05:06Z\"" + (pull ? ",\"pull_request\":{}" : "") + "}";
    }

    public static String treeEntry(final String path, final String type, final String mode, final String sha, final long size) {
        return "{\"path\":\"" + path + "\",\"type\":\"" + type + "\",\"mode\":\"" + mode + "\",\"sha\":\"" + sha + "\",\"size\":" + size
                + "}";
    }

    public static String blob(final String text) {
        return "{\"encoding\":\"base64\",\"content\":\"" + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8))
                + "\"}";
    }

    /** Sets up a repository with one issue, one pull request, comments on both and one markdown file. */
    public Map<String, String> repository(final String fullName, final String visibility, final String... collaborators) {
        final String base = "/repos/" + fullName;
        final List<String> users = new ArrayList<>();
        for (final String login : collaborators) {
            users.add(user(login));
        }
        final Map<String, String> ids = new LinkedHashMap<>();
        json(base, repo(fullName, visibility, true, false));
        json(base + "/collaborators", "[" + String.join(",", users) + "]");
        json(base + "/issues", "[" + issue(fullName, 1, "first issue", "issue body", false) + ","
                + issue(fullName, 2, "a change", "pull body", true) + "]");
        json(base + "/issues/comments",
                "[{\"issue_url\":\"https://api/repos/" + fullName
                        + "/issues/1\",\"body\":\"issue comment\"},{\"issue_url\":\"https://api/repos/" + fullName
                        + "/issues/2\",\"body\":\"pull talk\"}]");
        json(base + "/pulls/comments",
                "[{\"pull_request_url\":\"https://api/repos/" + fullName + "/pulls/2\",\"body\":\"review remark\",\"path\":\"a.java\"}]");
        json(base + "/git/trees/main",
                "{\"sha\":\"root\",\"truncated\":false,\"tree\":[" + treeEntry("README.md", "blob", "100644", "readme", 6) + "]}");
        json(base + "/git/blobs/readme", blob("readme " + fullName));
        return ids;
    }
}
