package com.pambrose.historywalk

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A published release can't be taken back, and neither can its tag, so the targets that publish one have to stop when
 * something is wrong, and say what. These run the Makefile's own targets in a scratch repository whose origin is a
 * folder beside it, with stand-ins for `gh` and `docker` first on the path, so nothing leaves the machine.
 */
class ReleaseTargetsTest : StringSpec() {
  private val scratch = tempdir("release-targets")

  init {
    "release-github releases the commit the image was built from, and moves master to it" {
      listOf("without a tag" to "true", "with a tag on that commit" to "git push -q origin develop:$TAG_REF")
        .forEach { (case, before) ->
          withClue(case) {
            val checkout = Checkout(case)
            checkout.git(before)
            checkout.make(RELEASE_GITHUB).exitCode shouldBe 0
            checkout.releasesCreated() shouldBe 1
            checkout.git("test $(git ls-remote origin refs/heads/master | cut -f1) = $(git rev-parse develop)")
          }
        }
    }

    // GitHub ignores --target when the tag exists, so it would release whatever commit the tag is on
    "release-github refuses a version whose tag is on another commit" {
      val checkout = Checkout("tag elsewhere")
      checkout.git("git push -q origin master:$TAG_REF")
      val run = checkout.make(RELEASE_GITHUB)
      run.exitCode shouldNotBe 0
      run.output shouldContain "bump the version"
      checkout.releasesCreated() shouldBe 0
    }

    "release-github creates nothing when it can't read the tags or ask for the release" {
      val unreadable = Checkout("release without origin")
      unreadable.git(LOSE_ORIGIN)
      val tags = unreadable.make(RELEASE_GITHUB)
      tags.exitCode shouldNotBe 0
      tags.output shouldContain TAGS_UNREADABLE
      unreadable.releasesCreated() shouldBe 0

      val signedOut = Checkout("release signed out", releaseAnswer = SIGNED_OUT)
      val release = signedOut.make(RELEASE_GITHUB)
      release.exitCode shouldNotBe 0
      release.output shouldContain RELEASE_UNKNOWN
      signedOut.releasesCreated() shouldBe 0
    }

    "release-promote tells an origin it can't read from a tag that isn't there" {
      val unreadable = Checkout("promote without origin")
      unreadable.git(LOSE_ORIGIN)
      val failed = unreadable.make(RELEASE_PROMOTE)
      failed.exitCode shouldNotBe 0
      failed.output shouldContain TAGS_UNREADABLE
      failed.output shouldNotContain NO_TAG

      val untagged = Checkout("promote without a tag").make(RELEASE_PROMOTE)
      untagged.exitCode shouldNotBe 0
      untagged.output shouldContain NO_TAG
    }

    "release-check tells a release that isn't there from a GitHub it can't ask" {
      val unreleased = Checkout("check unreleased").make(RELEASE_CHECK).output
      unreleased shouldNotContain RELEASE_EXISTS
      unreleased shouldNotContain RELEASE_UNKNOWN

      Checkout("check released", releaseAnswer = null).make(RELEASE_CHECK).output shouldContain RELEASE_EXISTS

      val signedOut = Checkout("check signed out", releaseAnswer = SIGNED_OUT).make(RELEASE_CHECK).output
      signedOut shouldNotContain RELEASE_EXISTS
      signedOut shouldContain "$RELEASE_UNKNOWN: $SIGNED_OUT"
    }

    // develop takes no direct push, an administrator's included
    "release-check sends an unpushed commit through a pull request" {
      val checkout = Checkout("check unpushed")
      checkout.git("git commit -q --allow-empty -m unpushed")
      checkout.make(RELEASE_CHECK).output shouldContain
        "HEAD is not origin/develop: pull, or merge your commits through a pull request"
    }
  }

  private data class Run(
    val exitCode: Int,
    val output: String,
  )

  // A checkout of develop, one commit past master, whose image is on Docker Hub. releaseAnswer is what gh says as it
  // fails to show the release, or null when GitHub has it.
  private inner class Checkout(
    name: String,
    releaseAnswer: String? = "release not found",
  ) {
    private val folder = scratch.resolve(name.replace(' ', '-')).apply { mkdirs() }
    private val work = folder.resolve("work").apply { mkdirs() }
    private val bin = folder.resolve("bin").apply { mkdirs() }

    init {
      File("Makefile").copyTo(work.resolve("Makefile"))
      work.resolve("gradle.properties").writeText("version=$VERSION\n")
      work.resolve("RELEASE_NOTES.md").writeText("## History Walk $VERSION\n\nNotes.\n")
      git(HISTORY)
      standIn("gh", GH)
      standIn("docker", DOCKER)
      releaseAnswer?.let { bin.resolve("gh.release").writeText("$it\n") }
      bin.resolve("docker.revision").writeText(run("git", "rev-parse", "develop").output)
    }

    fun git(script: String) {
      val run = run("bash", "-e", "-c", script)
      withClue("$script\n${run.output}") { run.exitCode shouldBe 0 }
    }

    fun make(target: String): Run = run("make", target)

    fun releasesCreated(): Int =
      bin
        .resolve("gh.log")
        .takeIf { it.exists() }
        ?.readLines()
        .orEmpty()
        .count { it.startsWith("release create $VERSION ") }

    private fun standIn(
      command: String,
      script: String,
    ) = bin.resolve(command).run {
      writeText(script)
      withClue("$command can be run") { setExecutable(true) shouldBe true }
    }

    // Only these variables are kept: make passes its own on, so a make release that runs this spec would have these
    // targets use its version and branch
    private fun run(vararg command: String): Run {
      val output = folder.resolve("output.txt")
      val process =
        ProcessBuilder(*command)
          .directory(work)
          .redirectErrorStream(true)
          .redirectOutput(output)
          .apply {
            environment().keys.retainAll(setOf("HOME", "TMPDIR"))
            environment() += SCRATCH_GIT_ENVIRONMENT + ("PATH" to "$bin${File.pathSeparator}${System.getenv("PATH")}")
          }.start()
      withClue("${command.joinToString(" ")} finished") { process.waitFor(60, TimeUnit.SECONDS) shouldBe true }
      return Run(process.exitValue(), output.readText())
    }
  }

  private companion object {
    private const val VERSION = "1.0.0"
    private const val TAG_REF = "refs/tags/$VERSION"
    private const val RELEASE_CHECK = "release-check"
    private const val RELEASE_GITHUB = "release-github"
    private const val RELEASE_PROMOTE = "release-promote"
    private const val LOSE_ORIGIN = "git remote set-url origin ../nowhere.git"
    private const val SIGNED_OUT = "HTTP 401: Bad credentials"
    private const val TAGS_UNREADABLE = "could not read the tags on origin"
    private const val NO_TAG = "origin has no tag $VERSION"
    private const val RELEASE_EXISTS = "GitHub already has a release $VERSION"
    private const val RELEASE_UNKNOWN = "could not ask GitHub for release $VERSION"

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

    // Logs each call. As on GitHub, creating a release tags its --target unless the tag is there already.
    private val GH =
      """
      #!/bin/sh
      echo "$*" >> "$0.log"
      case "$1 $2" in
        "release view") [ -f "$0.release" ] || exit 0; cat "$0.release" >&2; exit 1 ;;
        "release create") git push -q origin "$5:refs/tags/$3" || true ;;
        *) exit 1 ;;
      esac
      """.trimIndent()

    // Answers every call with the commit the image was built from
    private val DOCKER =
      """
      #!/bin/sh
      cat "$0.revision"
      """.trimIndent()
  }
}
