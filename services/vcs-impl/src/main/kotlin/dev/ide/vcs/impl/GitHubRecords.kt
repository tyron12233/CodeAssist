package dev.ide.vcs.impl

/** An issue, or the conversation half of a pull request. */
data class GitHubIssue(
    val number: Int,
    val title: String,
    val state: String,
    val author: String,
    val body: String = "",
    val labels: List<String> = emptyList(),
    val webUrl: String = "",
)

/** A comment on an issue or pull request. [path] and [line] are set for one made on a line of a diff. */
data class GitHubComment(val author: String, val body: String, val path: String? = null, val line: Int? = null)

data class GitHubPullRequest(
    val number: Int,
    val title: String,
    val state: String,
    val author: String,
    val body: String,
    val headBranch: String,
    val headSha: String,
    val baseBranch: String,
    val webUrl: String,
)

/** A file a pull request changes; [patch] is empty for a binary or very large one. */
data class GitHubFile(val path: String, val status: String, val additions: Int, val deletions: Int, val patch: String)

/** One run of a GitHub Actions workflow. [conclusion] is empty until it has finished. */
data class GitHubRun(
    val id: Long,
    val name: String,
    val title: String,
    val branch: String,
    val sha: String,
    val event: String,
    val status: String,
    val conclusion: String,
    val webUrl: String,
)

/** One job of a run, with the names of the steps that failed. */
data class GitHubJob(val id: Long, val name: String, val status: String, val conclusion: String, val failedSteps: List<String>)
