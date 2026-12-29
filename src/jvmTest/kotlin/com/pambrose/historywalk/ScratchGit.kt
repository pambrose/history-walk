package com.pambrose.historywalk

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.io.File
import java.util.concurrent.TimeUnit

/** How a command that [runInScratch] ran ended, and all it printed. */
internal data class ScratchRun(
  val exitCode: Int,
  val output: String,
)

/**
 * Runs [command] in the scratch [folder], away from the user's git settings. Of the variables this process has, it gets
 * only the few it needs, with [environment] added: git and make pass theirs on, so a spec run by a git hook would work
 * on the hook's repository, and one run by `make release` would use that release's version and branch.
 */
internal fun runInScratch(
  folder: File,
  vararg command: String,
  environment: Map<String, String> = emptyMap(),
): ScratchRun {
  val output = File.createTempFile("scratch-run", ".txt")
  try {
    val process =
      ProcessBuilder(*command)
        .directory(folder)
        .redirectErrorStream(true)
        .redirectOutput(output)
        .apply {
          environment().keys.retainAll(setOf("HOME", "PATH", "TMPDIR"))
          environment() += GIT_ENVIRONMENT + environment
        }.start()
    withClue("${command.joinToString(" ")} finished") { process.waitFor(60, TimeUnit.SECONDS) shouldBe true }
    return ScratchRun(process.exitValue(), output.readText())
  } finally {
    output.delete()
  }
}

private val GIT_ENVIRONMENT =
  mapOf(
    "GIT_CONFIG_GLOBAL" to "/dev/null",
    "GIT_CONFIG_NOSYSTEM" to "1",
    "GIT_AUTHOR_NAME" to "test",
    "GIT_AUTHOR_EMAIL" to "test@example.com",
    "GIT_COMMITTER_NAME" to "test",
    "GIT_COMMITTER_EMAIL" to "test@example.com",
  )
