# Development

How to run History Walk on your own machine, change it, and check a change the way CI will.

## What you need

- **JDK 25**. The Gradle wrapper picks the toolchain (`gradle/gradle-daemon-jvm.properties`).
- **Docker**, for the local database and for the JVM tests, which start their own Postgres with Testcontainers.
- **Chrome**, for the page's tests, which run in headless Chrome.
- A **Google OAuth client** with `http://localhost:8080/auth/callback` and `http://localhost:3000/auth/callback` as
  redirect URIs (see [Google sign-in](google-sign-in.md)).

## Local settings

Put your settings in `.env` at the top of the repository. It is gitignored; the IntelliJ run configurations and
`make docker-run` read it.

```bash
GOOGLE_CLIENT_ID=….apps.googleusercontent.com
GOOGLE_CLIENT_SECRET=…
OAUTH_CALLBACK_URL=http://localhost:3000/auth/callback
DBMS_URL=jdbc:postgresql://localhost:5452/jermain
TEACHER_EMAILS=you@athenian.org
SLIDES_VARIABLE_NAME=jermain
ALLOW_SLIDE_ACCESS=true
```

With a `localhost` callback, `SESSION_SECRET` may be left out: the server uses a fixed development secret and logs a
warning. The database defaults (`postgres` / `docker`) match `make db-start`.

`OAUTH_CALLBACK_URL` must match the port your browser uses: `3000` when you browse the `make client` dev server, `8080`
when you run the server alone.

## Running it

```bash
make db-start  # Postgres 18 in Docker, with the jermain and moses databases
make server    # the server on :8080, rebuilding as you edit
make client    # the page on :3000, with hot reload, proxying the server's routes to :8080
```

Then open `http://localhost:3000` and sign in.

`make db-start` serves Postgres on `127.0.0.1:5452` (`DB_PORT`), not the usual 5432, which another local Postgres may
hold. Docker fixes a container's image, port, and data directory when it makes it, so `make db-start` removes a
container made with another `DB_IMAGE`, `DB_PORT`, or `DB_DATA_DIR` and makes it again. The data stays in the
directory it mounted.

The dev server forwards `/auth`, the API, `/static`, and the teacher pages to the server
(`webpack.config.d/proxy.js`). A new server route the browser loads directly must be added there.

## Tests

| Command | Runs |
|---|---|
| `make tests` | The server's tests (Kotest, MockK, Testcontainers Postgres) and the page's tests (Kotest in headless Chrome). |
| `make js-tests` | The page's tests alone; no Docker needed. |
| `make all-tests` | Every test: `make tests`, then the Docker image built and smoke-tested (`make docker-smoke`). |
| `./gradlew jvmTest --tests 'com.pambrose.historywalk.AdminTest'` | One server spec. The page's tests always run whole. |
| `make coverage` | The tests, then Kover's coverage reports (`build/reports/kover/html/index.html`), and the coverage floor. |
| `make lint` / `make format` | Checks, or fixes, the Kotlin style. |
| `make advisories` | Checks the server's libraries against GitHub's advisory database and the security advisories each library's own project has published, which the database can lack. Needs `gh`, logged in. |
| `make ci` | Every CI gate but the Trivy scans of the image and the npm lock: lint, the workflow audit, the docs site's strict build, all tests, the Docker build, and the image's smoke test. Needs Docker, Chrome, zizmor, and uv. |

The JVM line coverage must stay at or above the floor in `build.gradle.kts` (90%); CI fails under it. Raise the floor
as coverage grows; never lower it to let a change through.

## Continuous integration

GitHub Actions runs these on every push to `develop` or `master` and every pull request into either:

| Workflow | Checks |
|---|---|
| Tests | The server's tests with coverage and the floor, and the page's tests in Chrome. |
| Lint | `make lint`. |
| Docker Image | Builds the jar and the image, and runs the smoke test. |
| Security | Builds the image and scans it with Trivy (Alpine, the Java runtime, and every library in the jar), and scans the client's npm lock (the packages webpacked into the page), each failing on a HIGH or CRITICAL vulnerability that has a fix. It also runs every Monday, on `master`, the last release, since a newly published vulnerability changes nothing in the repository. The findings from both branches and the weekly run, including those with no fix yet, appear under **Security → Code scanning**. |
| zizmor | Audits the workflow files, when they change. |
| Base Branch | On pull requests only: fails one into `master` from any branch but a `hotfix/` one, or from one that carries `develop`'s unreleased commits (see [Branches](#branches)). |
| Website | Builds the docs site when `website/`, `llms.txt`, `RELEASE_NOTES.md`, or the `Makefile` changes, on pull requests and pushes to `master`; on `master`, publishes it to GitHub Pages. |

And these on their own:

| Workflow | Does |
|---|---|
| Dependency Graph | On each push to `master`, reports the Java libraries to GitHub, so Dependabot can raise security alerts for them. |
| Advisories | Every Monday, runs `make advisories` on `master`, the last release, and fails when a security advisory covers one of its libraries. No pull request runs it, since a new advisory would fail them all. |
| Clean Up Workflow Runs | Every Monday, deletes the runs, and their logs, that are more than 30 days old, keeping each workflow's most recent run whatever its age, and every Trivy database saved in the Actions cache but the newest of `develop` and of `master` (about 1 GB each). **Run workflow** with *dry run* lists what it would delete. |

The Tests and Lint runs upload their reports as artifacts (test results, coverage, and lint reports), which you can
download from the run's page for 30 days; then they expire by themselves.

All actions are pinned to commit hashes, and Dependabot proposes their updates, as pull requests into `develop`.

Two GitHub apps, set up on their own sites rather than in the repository, also check every pull request. GitGuardian
looks for committed secrets. Codacy Static Code Analysis fails a pull request that adds any issue, such as a public
class or function with no KDoc comment, or a Markdown list with no blank line before it. Its findings are on the pull
request's page at [app.codacy.com](https://app.codacy.com/gh/pambrose/history-walk); with the Codacy Cloud CLI,
`codacy pull-request <number>` lists them.

## Branches

Pull requests go to `develop`, where every change waits for the next release. `master` holds the last release: it is the
default branch, the one GitHub shows visitors, and this site is published from it. Only two things move it:

- `make release`, which is cut from `develop` and ends by fast-forwarding `master` to the release.
- A [hotfix](releases.md#hotfixes), a pull request into `master` from a branch named `hotfix/…`, for a fix the last
  release can't wait for.

So branch from `develop`, and name it as the pull request's base, since GitHub offers `master`:

```bash
git fetch origin
git switch --no-track -c <branch> origin/develop
# ...commit, push...
gh pr create --base develop
```

Nobody can push to `develop` directly, administrators included: every change to it is a pull request.

The Base Branch check fails a pull request opened against `master` by mistake; `gh pr edit <number> --base develop`
moves it. Dependabot's version updates go to `develop` by themselves, but its security updates always open against
`master`, so move those the same way. Never merge, squash, or rebase `develop` into `master`: their histories would
part, and the next release could not fast-forward it.

## Merging a pull request

Merge a pull request, into either branch, once every check on it has passed. It doesn't need an approval.

```bash
gh pr checks <number>
gh pr merge <number> --squash --delete-branch
```

GitHub deletes the merged branch by itself, and `--delete-branch` deletes your local copy of it too.

The workflows don't run on a first-time contributor's pull request from a fork until you approve them on its page. Read
the change first, since they run its code.

GitHub requires only some of the checks: GitGuardian, `test`, `lint`, and `docker-image`, and `base-branch` on `master`.
It would also merge one whose image scan, npm lock scan, workflow audit, docs build, or Codacy check failed or is still
running, so read the list `gh pr checks` prints first:

- Every line should say `pass`, except the two jobs a pull request skips, `image-scan-upload` and `deploy`.
- GitGuardian's line has to say `pass`. When it finds a secret it says `skipping`, which GitHub accepts. A secret that
  was pushed is already public, so replace it, whatever becomes of the pull request.

GitHub refuses a pull request that is behind its base, even with every check green, as each one still open is once
another merges. `gh pr update-branch <number>` brings it up to date; then wait for the checks to run again.

The pull request that brings `master` back into `develop` after a [hotfix](releases.md#hotfixes) is the exception. Merge
it with `--merge` in place of `--squash`, and don't rebase it: `develop` has to keep `master`'s own commits.

On `develop` the required checks hold for administrators too. On `master` they don't, since `make release` has to push
to it, so an administrator can merge a hotfix whose checks failed, with `--admin`, which `gh` suggests when a merge is
refused, or the bypass option on the pull request's page. Don't do that: fix what failed, and merge once the checks
pass.

## Reporting a vulnerability

Report it privately, with **Report a vulnerability** on the repository's
[Security tab](https://github.com/pambrose/history-walk/security). An issue or a pull request is public from the moment
it is opened.

## Where things are

| Path | Holds |
|---|---|
| `src/commonMain` | What the server and the page share: the RPC interface (`Services.kt`), its data, the reason rule. |
| `src/jvmMain` | The server: routes, sign-in (`auth/`), the database (`dbms/`), the teacher pages (`Pages.kt`), the decks (`content/`). |
| `src/jsMain` | The page: `MainPanel.kt` (the walk), sign-in, the update check. |
| `src/jvmMain/resources/db/migration` | The Flyway migrations. |
| `AGENTS.md` | A detailed guide to the code, for people and coding agents. |

`AGENTS.md` in the repository goes deeper on every part: how moves are checked on the server, how sessions work, the
caching rules, and each test.
