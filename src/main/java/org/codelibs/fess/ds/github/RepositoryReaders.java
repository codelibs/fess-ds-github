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

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Turns the collaborators of a repository into the search roles of the users who may read it.
 */
public class RepositoryReaders {

    private static final Logger logger = LogManager.getLogger(RepositoryReaders.class);

    private static final String VERIFIED_EMAIL_QUERY = "query($org:String!,$cursor:String){organization(login:$org){"
            + "membersWithRole(first:100,after:$cursor){pageInfo{hasNextPage endCursor}"
            + "nodes{login organizationVerifiedDomainEmails(login:$org)}}}}";

    private static final String SAML_QUERY = "query($org:String!,$cursor:String){organization(login:$org){samlIdentityProvider{"
            + "externalIdentities(first:100,after:$cursor){pageInfo{hasNextPage endCursor}" + "nodes{user{login} samlIdentity{nameId}}}}}}";

    /** What a user of Fess is called. */
    public enum UserName {
        /** The GitHub login. */
        LOGIN,
        /** An email address of a domain the organization has verified. */
        VERIFIED_EMAIL,
        /** The NameID of the SAML identity of the organization. */
        SAML
    }

    private final GitHubClient client;

    private final UserName userName;

    /** Login to names, per organization, for the modes which need GraphQL. */
    private final Map<String, Map<String, Set<String>>> namesByOrganization = new HashMap<>();

    /**
     * Creates a resolver.
     *
     * @param client the client
     * @param userName what a user of Fess is called
     */
    public RepositoryReaders(final GitHubClient client, final UserName userName) {
        this.client = client;
        this.userName = userName;
    }

    /**
     * Returns the roles of the users who may read a repository. A user without a name is left out.
     *
     * @param owner the owner of the repository
     * @param repository the repository name
     * @return the roles
     */
    public List<String> getRoles(final String owner, final String repository) {
        final Set<String> logins = new LinkedHashSet<>();
        client.forEach("/repos/" + owner + "/" + repository + "/collaborators?affiliation=all", null, user -> {
            final String login = user.path("login").asText("");
            // only an explicit "cannot read" excludes a collaborator
            if (!login.isEmpty() && user.path("permissions").path("pull").asBoolean(true)) {
                logins.add(login);
            }
        });

        final SystemHelper systemHelper = ComponentUtil.getSystemHelper();
        final List<String> guestRoles = ComponentUtil.getFessConfig().getSearchGuestRoleList();
        final Set<String> roles = new LinkedHashSet<>();
        int unnamed = 0;
        for (final String login : logins) {
            final Set<String> names = getNames(owner, login);
            if (names.isEmpty()) {
                unnamed++;
            }
            for (final String name : names) {
                final String lower = name.toLowerCase(Locale.ROOT);
                final String role;
                if (userName == UserName.SAML) {
                    role = systemHelper.getSearchRoleByDirectoryUser(lower);
                } else {
                    // Fess drops everything up to a backslash from such a name, which would name someone else
                    role = lower.contains("\\") ? null : systemHelper.getSearchRoleByUser(lower);
                }
                if (role == null || guestRoles.contains(role)) {
                    logger.warn("A collaborator of {}/{} has a name which cannot be a user role and is left out.", owner, repository);
                } else {
                    roles.add(role);
                }
            }
        }
        if (unnamed > 0) {
            logger.warn("{} of {} collaborators of {}/{} have no {} name, so they cannot read its documents through Fess.", unnamed,
                    logins.size(), owner, repository, userName.name().toLowerCase(Locale.ROOT));
        }
        return List.copyOf(roles);
    }

    private Set<String> getNames(final String owner, final String login) {
        if (userName == UserName.LOGIN) {
            return Set.of(login);
        }
        return namesByOrganization.computeIfAbsent(owner.toLowerCase(Locale.ROOT), key -> loadNames(owner))
                .getOrDefault(login.toLowerCase(Locale.ROOT), Set.of());
    }

    private Map<String, Set<String>> loadNames(final String organization) {
        final Map<String, Set<String>> names = new HashMap<>();
        String cursor = null;
        do {
            final Map<String, Object> variables = new LinkedHashMap<>();
            variables.put("org", organization);
            variables.put("cursor", cursor);
            final JsonNode node =
                    client.graphql(userName == UserName.SAML ? SAML_QUERY : VERIFIED_EMAIL_QUERY, variables).path("organization");
            final JsonNode connection;
            if (userName == UserName.SAML) {
                final JsonNode provider = node.path("samlIdentityProvider");
                if (!provider.isObject()) {
                    throw new DataStoreException("The organization " + organization
                            + " has no SAML identity provider visible to these credentials, which user_name=saml needs.");
                }
                connection = provider.path("externalIdentities");
            } else {
                connection = node.path("membersWithRole");
            }
            if (!connection.path("nodes").isArray()) {
                throw new DataStoreException("GitHub returned no member list for the organization " + organization + ".");
            }
            for (final JsonNode item : connection.path("nodes")) {
                if (userName == UserName.SAML) {
                    addName(names, item.path("user").path("login").asText(""), item.path("samlIdentity").path("nameId").asText(""));
                } else {
                    item.path("organizationVerifiedDomainEmails")
                            .forEach(email -> addName(names, item.path("login").asText(""), email.asText("")));
                }
            }
            cursor = connection.path("pageInfo").path("hasNextPage").asBoolean() ? connection.path("pageInfo").path("endCursor").asText()
                    : null;
        } while (cursor != null);
        return names;
    }

    private static void addName(final Map<String, Set<String>> names, final String login, final String name) {
        if (!login.isEmpty() && !name.isBlank()) {
            names.computeIfAbsent(login.toLowerCase(Locale.ROOT), key -> new LinkedHashSet<>()).add(name);
        }
    }
}
