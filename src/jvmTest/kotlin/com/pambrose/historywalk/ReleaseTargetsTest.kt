package com.pambrose.historywalk

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * A published release can't be taken back, and neither can its tag, so the targets that publish one have to stop when
 * something is wrong, and say what. These run the Makefile's own targets in a scratch repository whose origin is a
 * folder beside it, with stand-ins for `gh` and `docker` first on the path, so nothing leaves the machine.
 */
class ReleaseTargetsTest : StringSpec() {
  private val scratch = tempdir("release-targets")

  // Every Checkout starts as a copy of this one, which takes a tenth of the time git takes to make the history
  private val template by lazy {
    scratch.resolve("template").also { folder ->
      val work = folder.resolve(WORK).apply { mkdirs() }
      File("Makefile").copyTo(work.resolve("Makefile"))
      work.resolve("gradle.properties").writeText("version=$VERSION\n")
      work.resolve("Dockerfile").writeText("FROM scratch\n")
      work.resolve("RELEASE_NOTES.md").writeText("## History Walk $VERSION\n\nNotes.\n")
      bash(work, HISTORY)
    }
  }

  init {
    "release-github releases the commit the image was built from, and moves master to it" {
      listOf("without a tag" to "true", "with a tag on that commit" to "git push -q origin develop:$TAG_REF")
        .forEach { (case, before) ->
          withClue(case) {
            val checkout = Checkout()
            checkout.git(before)
            checkout.make(RELEASE_GITHUB).exitCode shouldBe 0
            checkout.releasesCreated() shouldBe 1
            checkout.git("test $(git ls-remote origin refs/heads/master | cut -f1) = $(git rev-parse develop)")
          }
        }
    }

    // GitHub ignores --target when the tag exists, so it would release whatever commit the tag is on
    "release-github refuses a version whose tag is on another commit" {
      val checkout = Checkout()
      checkout.git("git push -q origin master:$TAG_REF")
      checkout.refuses(RELEASE_GITHUB, "bump the version")
    }

    "release-github creates nothing when it can't read the tags or ask for the release" {
      val unreadable = Checkout()
      unreadable.git(LOSE_ORIGIN)
      unreadable.refuses(RELEASE_GITHUB, TAGS_UNREADABLE)

      Checkout(SIGNED_OUT).refuses(RELEASE_GITHUB, RELEASE_UNKNOWN)
    }

    // An image called missing sends the user to make release, which refuses once the image is there
    "release-github says why it can't read the image, and what commit another image was built from" {
      val unreachable = Checkout(image = "echo '$TIMED_OUT' >&2; exit 1").refuses(RELEASE_GITHUB, TIMED_OUT)
      unreachable shouldContain "could not read pambrose/history-walk:$VERSION on Docker Hub"

      Checkout(image = "echo 0123abc").refuses(RELEASE_GITHUB, "was built from 0123abc, not")
      Checkout(image = "echo").refuses(RELEASE_GITHUB, "was built from an unnamed commit, not")
    }

    "release-promote tells an origin it can't read from a tag that isn't there" {
      val unreadable = Checkout()
      unreadable.git(LOSE_ORIGIN)
      unreadable.refuses(RELEASE_PROMOTE, TAGS_UNREADABLE) shouldNotContain NO_TAG

      Checkout().refuses(RELEASE_PROMOTE, NO_TAG)
    }

    "release-check tells a release that isn't there from a GitHub it can't ask" {
      val unreleased = Checkout().make(RELEASE_CHECK).output
      unreleased shouldNotContain RELEASE_EXISTS
      unreleased shouldNotContain RELEASE_UNKNOWN

      Checkout(RELEASED).refuses(RELEASE_CHECK, RELEASE_EXISTS)

      val signedOut = Checkout(SIGNED_OUT).refuses(RELEASE_CHECK, RELEASE_UNKNOWN)
      signedOut shouldNotContain RELEASE_EXISTS
      signedOut shouldContain BAD_CREDENTIALS
    }

    // The push comes last, after the clean build and every test, so Docker's lost emulator has to show up here
    "release-check refuses a Docker that can't build for a platform the push needs" {
      Checkout().make(RELEASE_CHECK).output shouldNotContain CANNOT_BUILD

      val unemulated = Checkout(build = NO_AMD64).refuses(RELEASE_CHECK, "$CANNOT_BUILD linux/amd64")
      unemulated shouldContain WRONG_FORMAT
      unemulated shouldNotContain "$CANNOT_BUILD linux/arm64"

      val stopped = Checkout(image = "exit 1", build = "exit 1").refuses(RELEASE_CHECK, "Docker is not running")
      stopped shouldNotContain CANNOT_BUILD
    }

    // develop takes no direct push, an administrator's included
    "release-check sends an unpushed commit through a pull request" {
      val checkout = Checkout()
      checkout.git("git commit -q --allow-empty -m unpushed")
      checkout.refuses(
        RELEASE_CHECK,
        "HEAD is not origin/develop: pull, or merge your commits through a pull request",
      )
    }
  }

  // A checkout of develop, one commit past master. releaseList is the shell gh runs when asked for the releases, build
  // the shell docker runs when asked to build, and image the shell it runs for anything else, such as the commit the
  // image was built from: the checkout's, unless given.
  private inner class Checkout(
    releaseList: String = UNRELEASED,
    image: String = "git rev-parse develop",
    build: String = "exit 0",
  ) {
    private val folder = createTempDirectory(scratch.toPath()).toFile().also { template.copyRecursively(it) }
    private val work = folder.resolve(WORK)
    private val bin = folder.resolve("bin").apply { mkdirs() }
    private val ghLog = bin.resolve("gh.log").apply { createNewFile() }

    init {
      standIn("gh", gh(releaseList))
      standIn("docker", docker(image, build))
    }

    fun git(script: String) = bash(work, script)

    fun make(target: String): ScratchRun =
      runInScratch(
        work,
        "make",
        target,
        environment = mapOf("PATH" to "$bin${File.pathSeparator}${System.getenv("PATH")}"),
      )

    // Runs a target that has to fail, saying why and creating no release, and returns what it printed
    fun refuses(
      target: String,
      reason: String,
    ): String {
      val run = make(target)
      run.exitCode shouldNotBe 0
      run.output shouldContain reason
      releasesCreated() shouldBe 0
      return run.output
    }

    fun releasesCreated(): Int = ghLog.readLines().count { it.startsWith("release create $VERSION ") }

    private fun standIn(
      command: String,
      script: String,
    ) = bin.resolve(command).run {
      writeText(script)
      withClue("$command can be run") { setExecutable(true) shouldBe true }
    }
  }

  private fun bash(
    work: File,
    script: String,
  ) {
    val run = runInScratch(work, "bash", "-e", "-c", script)
    withClue("$script\n${run.output}") { run.exitCode shouldBe 0 }
  }

  // Logs each call. As on GitHub, creating a release tags its --target unless the tag is there already.
  private fun gh(releaseList: String): String =
    """
    #!/bin/sh
    echo "$*" >> "$0.log"
    case "$1 $2" in
      "release list") $releaseList ;;
      "release create") git push -q origin "$5:refs/tags/$3" || true ;;
      *) exit 1 ;;
    esac
    """.trimIndent()

  private fun docker(
    image: String,
    build: String,
  ): String =
    """
    #!/bin/sh
    case "$1 $2" in
      "buildx build") $build ;;
      *) $image ;;
    esac
    """.trimIndent()

  private companion object {
    private const val WORK = "work"
    private const val VERSION = "1.0.0"
    private const val TAG_REF = "refs/tags/$VERSION"
    private const val RELEASE_CHECK = "release-check"
    private const val RELEASE_GITHUB = "release-github"
    private const val RELEASE_PROMOTE = "release-promote"
    private const val LOSE_ORIGIN = "git remote set-url origin ../nowhere.git"
    private const val BAD_CREDENTIALS = "HTTP 401: Bad credentials"
    private const val TIMED_OUT = "dial tcp: i/o timeout"
    private const val TAGS_UNREADABLE = "could not read the tags on origin"
    private const val NO_TAG = "origin has no tag $VERSION"
    private const val RELEASE_EXISTS = "GitHub already has a release $VERSION"
    private const val RELEASE_UNKNOWN = "could not ask GitHub for release $VERSION"
    private const val CANNOT_BUILD = "Docker could not run a build step for"
    private const val WRONG_FORMAT = "exec /bin/sh: exec format error"

    // What docker does when asked to build and it has no emulator for amd64
    private const val NO_AMD64 = "case \"$*\" in *linux/amd64*) echo '#5 0.160 $WRONG_FORMAT' >&2; exit 1 ;; esac"

    // What gh does when asked for the releases: it finds none, finds VERSION, or can't ask
    private const val UNRELEASED = "exit 0"
    private const val RELEASED = "echo $VERSION"
    private const val SIGNED_OUT = "echo '$BAD_CREDENTIALS' >&2; exit 1"

    private val HISTORY =
      """
      git init -q --bare ../origin.git
      git init -q -b master .
      git add .
      git commit -q -m previous
      git switch -q -c develop
      git commit -q --allow-empty -m release
      git remote add origin ../origin.git
      git push -q origin master develop
      """.trimIndent()
  }
}
