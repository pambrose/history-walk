package com.pambrose.historywalk

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Pull requests go to develop, and master holds the last release, which the docs site is published from (AGENTS.md's
 * Branches). This pins what that rests on: the branches the workflows run on, the Gradle cache they save, Dependabot's
 * target, the Base Branch check, and the release's fast-forward of master.
 */
class BranchWorkflowTest : StringSpec() {
  private val repository = tempdir("base-branch")

  init {
    beforeSpec {
      withClue("git made the scratch repository") { bash(HOTFIX_HISTORY) shouldBe 0 }
    }

    // One that left out develop would never check what is merged, and one that left out master would never check a hotfix
    "every workflow a push or pull request runs does so on develop and master, but those that publish from master" {
      val wrong =
        workflows().flatMap { workflow ->
          eventBranches(workflow.readLines()).mapNotNull { (event, branches) ->
            val expected = if (workflow.name to event in MASTER_ONLY) setOf(MASTER) else setOf(DEVELOP, MASTER)
            "${workflow.name} $event runs on $branches, not $expected".takeIf { branches != expected }
          }
        }
      wrong.shouldBeEmpty()
    }

    "each workflow left to master is still one that runs on a push" {
      MASTER_ONLY.forEach { (name, event) ->
        withClue("$name runs on $event") {
          eventBranches(WORKFLOWS.resolve(name).readLines()).map { it.first } shouldContain event
        }
      }
    }

    // A release commit is pushed to develop and then to master, so a group named for the commit alone would have the
    // second run cancel a first still going
    "no concurrency group is shared by a commit's runs on develop and master" {
      val shared = workflows().filter { "|| github.sha }}" in it.readText() }.map { it.name }
      shared.shouldBeEmpty()
    }

    // setup-gradle saves its cache only on the default branch unless told otherwise, and master moves only at a release
    "every setup-gradle step saves its cache on develop and master, and only there" {
      val steps =
        workflows().flatMap { workflow ->
          workflow
            .readText()
            .split("\n      - ")
            .filter { "uses: gradle/actions/setup-gradle@" in it }
            .map { workflow.name to it }
        }
      steps.shouldNotBeEmpty()
      steps.forEach { (name, step) ->
        withClue("$name's setup-gradle step") {
          step shouldContain
            "cache-read-only: \${{ github.ref != 'refs/heads/develop' && github.ref != 'refs/heads/master' }}"
        }
      }
    }

    // Its security updates ignore target-branch and open against master, where Base Branch fails them until retargeted
    "every Dependabot update goes to develop" {
      val updates = File(".github/dependabot.yml").readText().split("\n  - package-ecosystem:").drop(1)
      updates.shouldNotBeEmpty()
      updates.forEach { update ->
        withClue("the update for${update.lineSequence().first()}") {
          update shouldContain "\n    target-branch: develop\n"
        }
      }
    }

    // The script runs here as the workflow runs it, with the event's branch names in its environment. The workflow runs
    // for develop too, and for an edit, so retargeting a pull request replaces its failed run with a passing one.
    "the Base Branch check lets only a hotfix branch's pull request into master" {
      val workflow = WORKFLOWS.resolve("base-branch.yml").readLines()
      workflow.map { it.trim() } shouldContain "types: [ opened, reopened, synchronize, edited ]"
      val script = runScript(workflow)
      withClue("the branch names are read from the environment, never expanded into the script") {
        script shouldNotContain "\${{"
      }
      listOf(
        Triple(DEVELOP, "add-a-slide", true),
        Triple(DEVELOP, "hotfix/broken-link", true),
        Triple(MASTER, "hotfix/broken-link", true),
        Triple(MASTER, "add-a-slide", false),
        Triple(MASTER, DEVELOP, false),
        Triple(MASTER, "hotfix", false),
        Triple(MASTER, "hotfix-broken-link", false),
        Triple(MASTER, "fix/hotfix/broken-link", false),
      ).forEach { (base, head, passes) ->
        withClue("a pull request from $head into $base") {
          passesBaseBranch(script, base, head, FROM_MASTER) shouldBe passes
        }
      }
    }

    // The branch's name says nothing of where it was cut. The history here is the one a hotfix leaves: develop holds
    // unreleased work and, merged back, everything master does. The script needs both branches and the pull request's
    // commits, so the workflow has to check out the whole history.
    "the Base Branch check refuses a hotfix branch that carries develop's unreleased commits" {
      val workflow = WORKFLOWS.resolve("base-branch.yml").readLines()
      workflow.map { it.trim() } shouldContain "fetch-depth: 0"
      val script = runScript(workflow)
      listOf(FROM_MASTER to true, FROM_DEVELOP to false, DEVELOP to false).forEach { (cutFrom, passes) ->
        withClue("a hotfix branch at $cutFrom") {
          passesBaseBranch(script, MASTER, "hotfix/broken-link", cutFrom) shouldBe passes
        }
      }
    }

    // release-check refuses a release master could not fast-forward to, and release-promote's push is never forced, so
    // neither can drop a hotfix
    "a release is cut from develop, and ends by fast-forwarding master to it" {
      val makefile = File("Makefile").readLines()
      makefile shouldContainInOrder listOf("RELEASE_BRANCH ?= develop", "RELEASED_BRANCH := master")
      recipe(makefile, "release-check").joinToString("\n") shouldContain
        "git merge-base --is-ancestor origin/\$(RELEASED_BRANCH) HEAD"
      recipe(makefile, "release").last() shouldContain "release-github"
      recipe(makefile, "release-github").last() shouldContain "release-promote"
      val pushes = recipe(makefile, "release-promote").map { it.trim() }.filter { "git push" in it }
      pushes shouldBe listOf("git push --quiet origin \"\$\$tagged:refs/heads/\$(RELEASED_BRANCH)\" \\")
    }
  }

  private fun workflows(): List<File> =
    WORKFLOWS
      .listFiles { file -> file.extension in setOf("yml", "yaml") }
      .orEmpty()
      .sortedBy { it.name }
      .also { it.shouldNotBeEmpty() }

  // Each push or pull_request trigger in the workflow's `on:` block, with the branches it names (empty when none)
  private fun eventBranches(workflow: List<String>): List<Pair<String, Set<String>>> {
    withClue("the workflow's triggers are an on: block, one event to a line") { workflow shouldContain "on:" }
    val events = mutableListOf<Pair<String, Set<String>>>()
    var tracked = false
    workflow.dropWhile { it != "on:" }.drop(1).takeWhile { it.isBlank() || it.startsWith(" ") }.forEach { line ->
      EVENT.matchEntire(line)?.let { match ->
        tracked = match.groupValues[1] in setOf("push", "pull_request")
        if (tracked) events += match.groupValues[1] to emptySet()
      }
      BRANCHES.matchEntire(line)?.takeIf { tracked }?.let { match ->
        events[events.lastIndex] = events.last().first to match.groupValues[1]
          .split(",")
          .map { it.trim() }
          .toSet()
      }
    }
    return events
  }

  // The `run: |` block of the workflow's one step that has one, without its indentation
  private fun runScript(workflow: List<String>): String {
    val start = workflow.indexOfFirst { it.trim() == "run: |" }
    withClue("the workflow has a run: | step") { (start >= 0) shouldBe true }
    val indent = workflow[start].indexOf("run:")
    return workflow
      .drop(start + 1)
      .takeWhile { line -> line.isBlank() || line.indexOfFirst { it != ' ' } > indent }
      .joinToString("\n")
      .trimIndent()
  }

  private fun passesBaseBranch(
    script: String,
    base: String,
    head: String,
    commit: String,
  ): Boolean = bash(script, mapOf("BASE_REF" to base, "HEAD_REF" to head, "HEAD_SHA" to commit)) == 0

  // The exit code of a script run as a workflow runs one, in the scratch repository, away from the user's git settings
  private fun bash(
    script: String,
    environment: Map<String, String> = emptyMap(),
  ): Int {
    val process =
      ProcessBuilder("bash", "-e", "-c", script)
        .directory(repository)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .apply { environment() += GIT_ENVIRONMENT + environment }
        .start()
    withClue("bash ran the script") { process.waitFor(30, TimeUnit.SECONDS) shouldBe true }
    return process.exitValue()
  }

  // A target's recipe: the tab-indented lines after its rule, `target: ## help`, not a `target: VARIABLE := value` line
  private fun recipe(
    makefile: List<String>,
    target: String,
  ): List<String> {
    val start = makefile.indexOfFirst { it.startsWith("$target: ## ") }
    withClue("the Makefile has a $target target") { (start >= 0) shouldBe true }
    return makefile.drop(start + 1).takeWhile { it.startsWith("\t") }
  }

  private companion object {
    private val WORKFLOWS = File(".github/workflows")
    private const val DEVELOP = "develop"
    private const val MASTER = "master"
    private const val FROM_MASTER = "from-master"
    private const val FROM_DEVELOP = "from-develop"
    private val EVENT = Regex("""^ {2}([a-z_]+):.*""")
    private val BRANCHES = Regex("""^ {4}branches: \[(.*)]\s*""")

    // These publish from master, the last release: GitHub's alerts read the default branch's dependency graph, and the
    // docs site describes what the walks run
    private val MASTER_ONLY = setOf("dependency-graph.yml" to "push", "website.yml" to "push")

    private val GIT_ENVIRONMENT =
      mapOf(
        "GIT_CONFIG_GLOBAL" to "/dev/null",
        "GIT_CONFIG_NOSYSTEM" to "1",
        "GIT_AUTHOR_NAME" to "test",
        "GIT_AUTHOR_EMAIL" to "test@example.com",
        "GIT_COMMITTER_NAME" to "test",
        "GIT_COMMITTER_EMAIL" to "test@example.com",
      )

    // A release, then work on develop, a hotfix on master, and master merged back into develop; then a branch cut from
    // each, with a fix of its own. The workflow's checkout has the two branches as origin's.
    private val HOTFIX_HISTORY =
      """
      git init -q -b master .
      git commit -q --allow-empty -m release
      git switch -q -c develop
      git commit -q --allow-empty -m unreleased
      git switch -q master
      git commit -q --allow-empty -m hotfix
      git switch -q develop
      git merge -q --no-ff -m merge-back master
      git switch -q -c $FROM_DEVELOP develop
      git commit -q --allow-empty -m fix
      git switch -q -c $FROM_MASTER master
      git commit -q --allow-empty -m fix
      git update-ref refs/remotes/origin/master master
      git update-ref refs/remotes/origin/develop develop
      """.trimIndent()
  }
}
