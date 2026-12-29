package com.pambrose.historywalk

/** What git needs in its environment to run in a scratch repository, away from the user's own git settings. */
internal val SCRATCH_GIT_ENVIRONMENT =
  mapOf(
    "GIT_CONFIG_GLOBAL" to "/dev/null",
    "GIT_CONFIG_NOSYSTEM" to "1",
    "GIT_AUTHOR_NAME" to "test",
    "GIT_AUTHOR_EMAIL" to "test@example.com",
    "GIT_COMMITTER_NAME" to "test",
    "GIT_COMMITTER_EMAIL" to "test@example.com",
  )
