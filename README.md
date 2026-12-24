GitHub Data Store for Fess
[![Java CI with Maven](https://github.com/codelibs/fess-ds-github/actions/workflows/maven.yml/badge.svg)](https://github.com/codelibs/fess-ds-github/actions/workflows/maven.yml)
==========================

> **Experimental.** This plugin is new, and its parameters and behaviour may change. Try it, and if
> something does not work as you expect, please report it in
> [Issues](https://github.com/codelibs/fess-ds-github/issues).

## Overview

GitHub Data Store is an extension for Fess Data Store Crawling. It indexes the issues, pull requests
and text files of GitHub repositories, and limits each document to the users who may read its
repository.

It needs Fess 15.11 or later: an older Fess removes the documents of earlier crawls when a crawl
fails.

## GitHub Data Store or Git Data Store?

[Git Data Store](https://github.com/codelibs/fess-ds-git) (`fess-ds-git`) also reads repositories.
They overlap only in the text files of a default branch.

| | Git Data Store | GitHub Data Store |
| --- | --- | --- |
| Indexes | Files of any Git repository, binary formats through extractors | Issues, pull requests, comments and text files of GitHub |
| Reads | Clones the repository and reads the changes since the last crawl | Calls the GitHub API and reads everything each time |
| Permissions | Set in the data config | Taken from who may read each repository |

Use Git Data Store for source code or for a Git server other than GitHub, and GitHub Data Store for
issues and pull requests or for permissions per repository. To use both on the same repositories, set
`content=issues,pulls` here so that files are not indexed twice. The files indexed by Git Data Store
then have the permissions of its data config, not those of the repository.

## Installation

There is no released version yet. Build the jar with `mvn package`, place it in
`$FESS_HOME/app/WEB-INF/plugin` (`/usr/share/fess/app/WEB-INF/plugin` for a package install) and
restart Fess.

## Crawling Setting

Create the configuration under Crawler > Data Store, with `GitHubDataStore` as the handler name.

Parameter:

```
app_id=123456
installation_id=7890123
private_key=-----BEGIN RSA PRIVATE KEY-----\nMIIE...\n-----END RSA PRIVATE KEY-----\n
repositories=example/app,example/docs
user_name=saml
```

Script:

```
url=github.url
title=github.title
content=github.content
digest=github.content
last_modified=github.updated
```

### Script fields

| Field | Description |
| --- | --- |
| `github.type` | `issue`, `pull_request` or `file`. |
| `github.repository` | `owner/name`. |
| `github.url` | The page on GitHub. |
| `github.title` | The title, or the path of a file. |
| `github.content` | The body followed by the comments and review comments, or the text of a file. |
| `github.number`, `github.author`, `github.labels`, `github.state` | Issues and pull requests. |
| `github.created`, `github.updated` | Issues and pull requests. |
| `github.path` | Files. |

## Parameters

| Parameter | Description | Default |
| --- | --- | --- |
| `token` | A personal access token. | |
| `app_id`, `private_key`, `installation_id` | A GitHub App installation, used when `token` is not set. `private_key` is the PEM on one line with `\n` for the line breaks. | |
| `api_url` | For GitHub Enterprise Server, `https://host/api/v3`. | `https://api.github.com` |
| `repositories` | Comma-separated `owner/name`. Empty means every repository of the installation, or every one the token can see. | |
| `include_archived` | Whether listed archived repositories are crawled. A repository named in `repositories` is always crawled. | `false` |
| `content` | Any of `issues`, `pulls`, `files`. | `issues,pulls,files` |
| `file_suffixes` | Suffixes of the files to index, from the default branch. | `.md,.txt,.rst,.adoc` |
| `max_file_size` | Larger files are skipped (bytes). | `10485760` |
| `permission_sync` | Whether the roles come from the repository. | `true` |
| `user_name` | What a Fess user is called: `login`, `verified_email` or `saml`. Required while `permission_sync` is on. | |
| `default_permissions` | Permissions such as `{role}admin`, added to every document. | |
| `public_permissions` | Permissions added to the documents of public repositories, such as `{role}guest`. | |
| `max_retry_count` | Retries of a failed request. | `3` |
| `max_rate_limit_wait` | Seconds one crawl may spend waiting for rate limits. | `14400` |
| `connection_timeout`, `read_timeout` | Milliseconds. | `10000`, `30000` |

`token` and `private_key` are not visible to scripts, and Fess encrypts them.

## Permissions

With `permission_sync` on, the roles of a document are the collaborators of its repository -
including those who have access through a team, the base permission of the organization or as an
owner - plus `default_permissions`, plus `public_permissions` for a public repository. The
**Permissions** field of the data config is not applied, and there are no team or group roles.

`user_name` says which name of a GitHub user matches the name Fess knows:

| `user_name` | Name | Notes |
| --- | --- | --- |
| `saml` | NameID of the SAML identity in the organization | Needs SAML single sign-on on the organization. |
| `verified_email` | Email addresses of a domain the organization has verified | Organization members only; outside collaborators get no role. |
| `login` | The GitHub login | Only where logins come from your directory (Enterprise Managed Users, GitHub Enterprise Server). A login is chosen by its owner, so elsewhere it can equal the name of another person in Fess. |

Names are lowercased. A collaborator without a name is left out and reported in the log.
`default_permissions` must not grant the guest role; use `public_permissions` for public
repositories. An internal repository is treated as private.

`{role}guest` reaches anonymous searches only: a signed-in Fess user does not have the guest role. To
show public repositories to signed-in users as well, add a permission they all have to
`public_permissions`, such as `{role}guest,{group}staff`.

With `permission_sync=false`, the **Permissions** field of the data config applies, plus
`default_permissions` and `public_permissions`.

### What the credentials need

A GitHub App needs at least read access to the repository metadata, contents, issues and pull
requests, and for `saml` or `verified_email` to the organization members. GitHub shows the collaborators of a
repository only to credentials with enough access to it; a personal access token needs push access,
so list the repositories in `repositories` if the token only reads some of them.

## Failures and revocation

Every crawl reads everything. When a repository, a listing, a permission lookup or a file cannot be
read, or a document cannot be indexed, the rest is still crawled and then the crawl fails, so Fess
keeps the documents of the previous crawls. The crawler job still ends as `ok`; the failed repositories are in the failure
URLs.

While `permission_sync` is on, `keep_expires_docs=false` is set unless the data config sets it, so a
crawl which succeeds removes the documents which were not read, including those with the roles of a
user whose access was revoked. **While crawls fail, those documents stay searchable until they
expire** (the cleanup period, 3 days by default), so watch the failure URLs.

Disabled issues and an empty repository are not failures.

## Large installations

Each file takes one request. A crawl which needs more than the rate limit of the credentials waits
for the limit to reset, up to `max_rate_limit_wait` in total (four hours by default, about five
windows). Raise it, or index less with `repositories`, `content` and `file_suffixes`, if a crawl
fails for that reason.

## Limitations

- No incremental crawl. The comments of a repository are held in memory while it is crawled.
- Discussions, wikis, attachments and the history of files are not indexed.
