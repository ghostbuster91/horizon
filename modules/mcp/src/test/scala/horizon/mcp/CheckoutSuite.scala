package horizon.mcp

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files as JFiles

import cats.effect.IO
import org.eclipse.jgit.api.Git
import weaver.SimpleIOSuite

import horizon.client.RepoSlug

/** [[Checkout]] over a real git repository, built with JGit in a temporary directory as
  * the LSP's `NavigatorSuite` builds its own.
  */
object CheckoutSuite extends SimpleIOSuite {

  test("a checkout names its origin, walks HEAD's first parents and reads only its own files") {
    fs2.io.file.Files[IO].tempDirectory.use { parent =>
      for {
        commits <- IO.blocking {
                     val base    = parent.toNioPath.toRealPath()
                     val root    = base.resolve("repo")
                     val outside = base.resolve("outside-secret.txt")
                     JFiles.createDirectories(root)
                     JFiles.writeString(outside, "secret\n", UTF_8)
                     val git = Git.init().setDirectory(root.toFile).setInitialBranch("main").call()
                     try {
                       val config = git.getRepository.getConfig
                       config.setString(
                         "remote",
                         "origin",
                         "url",
                         "https://ghe.example.com/acme/billing.git"
                       )
                       config.save()
                       JFiles.createDirectories(root.resolve("src"))
                       def commit(text: String): String = {
                         JFiles.writeString(root.resolve("src/Main.java"), text, UTF_8)
                         git.add().addFilepattern(".").call()
                         git
                           .commit()
                           .setMessage(text)
                           .setAuthor("t", "t@example.com")
                           .setSign(false)
                           .call()
                           .name
                       }
                       val first  = commit("one\n")
                       val second = commit("two\n")
                       JFiles.writeString(root.resolve("src/Main.java"), "uncommitted\n", UTF_8)
                       JFiles.createSymbolicLink(root.resolve("src/LinkOutside.java"), outside)
                       JFiles.createSymbolicLink(
                         root.resolve("src/LinkGit.java"),
                         root.resolve(".git/config")
                       )
                       List(second, first)
                     } finally git.close()
                   }
        found     <- Checkout.discover(parent.toNioPath.resolve("repo/src"))
        local     <- IO.fromOption(found)(AssertionError("no checkout found"))
        ancestry  <- local.ancestry
        main      <- local.read("src/Main.java")
        missing   <- local.read("src/Gone.java")
        escaped   <- local.read("../outside.txt")
        symlink   <- local.read("src/LinkOutside.java")
        gitDirect <- local.read(".git/config")
        gitLink   <- local.read("src/LinkGit.java")
        nulPath   <- local.read("src/Main\u0000.java")
        directory <- local.read("src")
      } yield expect.same(RepoSlug("acme", "billing"), local.repository) and
        expect.same(commits, ancestry) and
        expect.same(Some("uncommitted\n"), main) and
        expect.same(
          (None, None, None, None, None, None, None),
          (missing, escaped, symlink, gitDirect, gitLink, nulPath, directory)
        )
    }
  }

  test("outside a git checkout there is none") {
    fs2.io.file
      .Files[IO]
      .tempDirectory
      .use(dir => Checkout.discover(dir.toNioPath).map(found => expect(found.isEmpty)))
  }
}
