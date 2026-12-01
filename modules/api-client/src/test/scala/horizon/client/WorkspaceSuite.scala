package horizon.client

import cats.effect.IO
import org.eclipse.jgit.api.Git
import org.http4s.Uri
import weaver.SimpleIOSuite

/** The checkout's pure pieces: the buffer ↔ snapshot line map, reading `owner/name` off a
  * git remote, GraphQL endpoint resolution, and bare-repository discovery.
  */
object WorkspaceSuite extends SimpleIOSuite {

  private val snapshot = List("a", "b", "c", "d", "e").mkString("\n") + "\n"

  pureTest("identical texts map every line to itself") {
    val map = LineMap.between(snapshot, snapshot)
    expect.all((0 to 4).forall(l => map.toSnapshot(l).contains(l)))
  }

  pureTest("CRLF and trailing-newline differences do not mark unchanged lines as edited") {
    val crlf = List("a", "b", "c", "d", "e").mkString("\r\n")
    val map  = LineMap.between(snapshot, crlf)
    expect.all(
      map.isIdentity,
      (0 to 4).forall(l => map.toSnapshot(l).contains(l)),
      map.toSnapshot(-1).isEmpty,
      map.toBuffer(-1).isEmpty
    )
  }

  pureTest("out-of-range lines return None on non-identity line maps") {
    val buffer = List("a", "b", "X", "d", "e").mkString("\n") + "\n"
    val map    = LineMap.between(snapshot, buffer)
    expect.all(
      map.toSnapshot(-1).isEmpty,
      map.toSnapshot(5).isEmpty,
      map.toBuffer(-1).isEmpty,
      map.toBuffer(5).isEmpty
    )
  }

  pureTest("lines inserted above shift the lines below; the inserted lines have no counterpart") {
    val buffer = List("a", "new1", "new2", "b", "c", "d", "e").mkString("\n") + "\n"
    val map    = LineMap.between(snapshot, buffer)
    expect.all(
      map.toSnapshot(0).contains(0),
      map.toSnapshot(1).isEmpty,
      map.toSnapshot(2).isEmpty,
      map.toSnapshot(3).contains(1),
      map.toSnapshot(6).contains(4)
    )
  }

  pureTest("deleted and edited lines: the edit has no answer, the rest moves up") {
    // "b" deleted, "d" edited.
    val buffer = List("a", "c", "D!", "e").mkString("\n") + "\n"
    val map    = LineMap.between(snapshot, buffer)
    expect.all(
      map.toSnapshot(0).contains(0),
      map.toSnapshot(1).contains(2),
      map.toSnapshot(2).isEmpty,
      map.toSnapshot(3).contains(4)
    )
  }

  pureTest("the map runs back from the snapshot to the buffer, around the same hunks") {
    // "b" deleted, "d" edited, "x" inserted after "e".
    val buffer = List("a", "c", "D!", "e", "x").mkString("\n") + "\n"
    val map    = LineMap.between(snapshot, buffer)
    expect.all(
      map.toBuffer(0).contains(0),
      map.toBuffer(1).isEmpty,
      map.toBuffer(2).contains(1),
      map.toBuffer(3).isEmpty,
      map.toBuffer(4).contains(3),
      !map.isIdentity,
      LineMap.between(snapshot, snapshot).isIdentity
    )
  }

  pureTest("owner/name comes off every remote URL form git accepts") {
    expect.all(
      RemoteUrl.slug("https://github.com/sbt/zinc.git").contains(RepoSlug("sbt", "zinc")),
      RemoteUrl.slug("https://ghe.example.com/acme/widgets").contains(RepoSlug("acme", "widgets")),
      RemoteUrl.slug("git@github.com:sbt/sbt.git").contains(RepoSlug("sbt", "sbt")),
      RemoteUrl
        .slug("ssh://git@ghe.example.com:2222/acme/widgets.git")
        .contains(RepoSlug("acme", "widgets")),
      RemoteUrl.slug("/srv/git/local.git").isEmpty
    )
  }

  pureTest("GraphQLClient.endpoint preserves base URL path prefixes") {
    expect.all(
      GraphQLClient
        .endpoint(Uri.unsafeFromString("https://horizon.example.com"))
        .renderString == "https://horizon.example.com/api/graphql",
      GraphQLClient
        .endpoint(Uri.unsafeFromString("https://horizon.example.com/"))
        .renderString == "https://horizon.example.com/api/graphql",
      GraphQLClient
        .endpoint(Uri.unsafeFromString("https://corp.example.com/horizon"))
        .renderString == "https://corp.example.com/horizon/api/graphql",
      GraphQLClient
        .endpoint(Uri.unsafeFromString("https://corp.example.com/horizon/"))
        .renderString == "https://corp.example.com/horizon/api/graphql"
    )
  }

  test("WorkspaceRepo.discover returns None on a bare git repository instead of throwing") {
    fs2.io.file.Files[IO].tempDirectory.use { dir =>
      for {
        _ <- IO.blocking {
               val git = Git.init().setBare(true).setDirectory(dir.toNioPath.toFile).call()
               try {
                 val cfg = git.getRepository.getConfig
                 cfg.setString("remote", "origin", "url", "https://github.com/acme/bare.git")
                 cfg.save()
               } finally git.close()
             }
        found <- WorkspaceRepo.discover(dir.toNioPath)
      } yield expect.same(None, found)
    }
  }
}
