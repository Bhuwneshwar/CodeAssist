package dev.ide.core.build

import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HybridGradleRunnerTest {

    @Test
    fun detectsGitHubRepoBranchAndStarterWorkflow() {
        val dir = createTempDirectory("hybrid-gradle-test")
        try {
            val git = Files.createDirectories(dir.resolve(".git"))
            Files.write(
                git.resolve("config"),
                """
                [core]
                    repositoryformatversion = 0
                [remote "origin"]
                    url = https://github.com/Bhuwneshwar/SampleApp.git
                    fetch = +refs/heads/*:refs/remotes/origin/*
                """.trimIndent().toByteArray(Charsets.UTF_8),
            )
            Files.write(git.resolve("HEAD"), "ref: refs/heads/feature/ui\n".toByteArray(Charsets.UTF_8))

            val info = assertNotNull(HybridGradleRunner.detectGitHubRepo(dir))
            assertEquals("Bhuwneshwar", info.owner)
            assertEquals("SampleApp", info.repo)
            assertEquals("feature/ui", info.branch)

            val wfFile = HybridGradleRunner.createStarterWorkflow(dir)
            assertTrue(Files.isRegularFile(wfFile))

            val wfs = HybridGradleRunner.discoverLocalWorkflows(dir)
            assertEquals(1, wfs.size)
            assertEquals("Androm Studio Cloud Build", wfs[0].name)
            assertTrue(wfs[0].supportsDispatch)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun parsesSshGitHubSlugAndRunsLocalShellCommand() {
        val slug = assertNotNull(HybridGradleRunner.parseGitHubSlug("git@github.com:octocat/Hello-World.git"))
        assertEquals("octocat" to "Hello-World", slug)

        val dir = createTempDirectory("hybrid-shell-test")
        try {
            val lines = ArrayList<String>()
            val code = HybridGradleRunner.runLocalCommand(dir.toFile(), "echo hybrid-ok") { lines += it }.getOrThrow()
            assertEquals(0, code)
            assertTrue(lines.any { it.contains("hybrid-ok") })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
