package com.example.multibuild.git;

import com.example.multibuild.testutil.TestGit;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static com.example.multibuild.testutil.Fixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

// A branch named like a file/directory in the repo ("feature/" dir + "feature" branch) must not make
// git ask to disambiguate ("'feature' could be both a local file and a tracking branch").
class BranchNamedLikePathTest {

    @TempDir
    Path tempDir;

    static String[] implementations() {
        return new String[] {"jgit", "native"};
    }

    @ParameterizedTest
    @MethodSource("implementations")
    void checkoutOfBranchNamedLikeADirectory(String impl) throws Exception {
        GitService git = BranchResetContractTest.git(impl);
        Path remote = TestGit.initRemote("repo-a", tempDir);
        write(remote.resolve("feature/notes.txt"), "dir named like the branch");
        write(remote.resolve("release"), "file named like a new branch");
        try (Git r = Git.open(remote.toFile())) {
            r.add().addFilepattern(".").call();
            r.commit().setMessage("paths named like branches").call();
            r.branchCreate().setName("feature").call();
        }
        Path work = git.cloneRepo(remote.toUri().toString(), tempDir.resolve("work/repo-a"));

        // only on the remote -> creates the local tracking branch
        assertThat(git.checkoutOrCreateBranch(work, "feature", "main")).isFalse();
        assertThat(head(work)).isEqualTo("feature");

        // already local
        git.createFreshBranch(work, "main", "main");
        assertThat(git.checkoutOrCreateBranch(work, "feature", "main")).isFalse();
        assertThat(head(work)).isEqualTo("feature");

        // new branch named like a file
        assertThat(git.checkoutOrCreateBranch(work, "release", "main")).isTrue();
        assertThat(head(work)).isEqualTo("release");
        assertThat(Files.readString(work.resolve("release"))).isEqualTo("file named like a new branch");
    }

    private static String head(Path work) throws Exception {
        try (Git r = Git.open(work.toFile())) {
            return r.getRepository().getBranch();
        }
    }
}
