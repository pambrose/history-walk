# Releases and updates

## Versions

Two numbers in `gradle.properties` describe a release:

`version`
:   The release, such as `1.5.1`. `/version` reports it, the page logs it in the browser's console, and it tags the
    Docker image. Bump it for every release.

`apiVersion`
:   The version of the interface between the page and the server. Increment it **only** when that interface
    (`IContentService` and the data it carries) changes, or when a release must replace pages already open. A
    change of `apiVersion` makes every open page reload (below); a release that leaves it alone reaches each page at
    its next load. The interface includes the paths the page calls the server at, which Kilua RPC names after the
    manager class it generates, so a Kilua RPC upgrade that renames that class changes them, as 1.4.0's did.

## Shipping a release

1. Bump `version` in `gradle.properties` (and `apiVersion`, if the interface changed), and add the version's sections
   to `CHANGELOG.md` (`## [1.5.1] - <date>`) and `RELEASE_NOTES.md` (`## History Walk 1.5.1 — <date>`, ending with a
   `**Full Changelog**:` link). Merge it all to `master`, with CI green.
2. On an up-to-date `master`, run `make release-check`. It publishes nothing; it lists every reason the checkout
   can't be released yet: a dirty tree, another branch, a commit not on GitHub, a missing changelog or release-notes
   section, a tag or GitHub release that already exists, CI that hasn't passed for the commit (the Tests, Lint, Docker
   Image, and Security workflows must all have run, the Security workflow's scans of the image and of the client's npm
   lock included), Docker not running, or the version already on Docker Hub.
3. Run `make release`. It runs `release-check` again, then lists every commit since the last release with its pull
   request and who merged it, and asks whether you recognize them all. A commit marked `!` is one you did not merge
   through a pull request: answer no, and read it on GitHub before building anything, since a build runs its code on
   your machine. `make release-commits` shows the same list on its own.
   After a yes it runs a clean build and the CI gates (`make ci`, all but the Trivy scans, which CI runs), then asks
   once more.
   Then it pushes the image to Docker Hub (`pambrose/history-walk:<version>` and `:latest`, amd64 and arm64), built
   from the jar `make ci` just tested, and creates the GitHub release: tag `1.5.1`, title `v1.5.1`, and the version's
   section of `RELEASE_NOTES.md` as its notes. If the checkout changes while `make ci` runs, it publishes nothing.
   If the GitHub release fails after the push (`gh` signed out, the network), run `make release-github` to finish it:
   it checks that the image on Docker Hub was built from the current commit, then creates the release.
   GitHub keeps a published release as it is: its tag can't be moved, and the version can't be used again, even once
   the release is deleted. Its title and notes can still be edited. Fix a bad release with a new version.
4. Deploy each walk: on Railway, `make railway-redeploy` pulls the new image and waits until each walk reports the new
   version. Each deployment migrates its database as it starts, so when the release notes list a migration that moves
   stored data (1.3.0's `V005` moves saved places to renamed slides), take a [backup](database.md) of each walk's
   database first, and deploy outside class time.

## What open pages do

An open page asks the server every minute (`CLIENT_VERSION_CHECK_INTERVAL_SECS`) whether it is current, as long as
someone is using it. The server compares only the page's `apiVersion` with its own.

A page nobody has clicked, typed, scrolled, or moved the mouse in for 5 minutes, or one in a background tab or a
minimized window, stops asking. The first thing anyone does in it, or bringing it back into view, has it ask at once,
then every minute again. So a page forgotten on a computer, even one signed out behind the sign-in dialog, stops calling
the server, and an out-of-date page nobody is using shows its dialog when someone comes back to it.

- **Same `apiVersion`**: nothing happens. The page keeps working, and runs the new release's page the next time it is
  loaded.
- **Different `apiVersion`**: the page shows an **Application Update** dialog, *A new version of History Walk is
  available. Please click here to reload this page and continue.* A minute later
  (`CLIENT_RELOAD_WARNING_INTERVAL_SECS`), it shows a countdown, *Reloading this page in N seconds…*, and reloads
  itself.

The dialog and the reload wait while another dialog is open or a student is writing a reason, so nothing typed is
lost; every move before that is already saved. If a reload brings back the old page (a cache still serving the old
bundle), the page doesn't loop: it shows the dialog once and stops reloading itself in that tab.

A page can only learn it is out of date by reaching the server. When a release changes the paths the page calls
the server at, as 1.4.0 did, a page loaded before it reaches nothing: its check fails quietly, and every click shows
*Something went wrong, so nothing changed. Please try again.* (or, for a reason, *…your reason was not saved*) until
someone reloads it. Deploy such a release outside class time, and have anyone with the walk open reload it. A reason
that was not saved is kept in the tab: after the reload, making the same choice again brings it back.

## Caching

The page's script, `main.bundle.js`, has the same name in every release, so caches must check it every time. The
server makes sure they do:

| What | `Cache-Control` | Effect |
|---|---|---|
| The page (`/`), `main.bundle.js`, and images under `/static` | `no-cache, private` with an `ETag` | Browsers ask each time and get a short *304 Not Modified* when nothing changed; a new release is picked up at the next load. No shared cache keeps a copy. |
| Sign-in, sign-out, the reset, the class pages, the admin page | `no-store, private` | Never stored anywhere, so Back after a sign-out on a shared computer shows nothing. |

A cache or CDN put in front of a deployment must honor these headers: one that ignores them would serve old bundles
after a release, and could cache per-user pages.

## Dependencies

| Command | Does |
|---|---|
| `make versions` | Lists the dependencies that have newer versions. |
| `make versions-all` | The full dependency report. |
| `make upgrade-wrapper GRADLE_VERSION=x.y.z` | Upgrades the Gradle wrapper, recording the distribution's checksum, which the wrapper then checks. |

Dependabot proposes updates to GitHub Actions and to the Docker base image, and security fixes for the Java
libraries. Other library updates are made by hand from `make versions`.
