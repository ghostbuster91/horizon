package horizon.client

import java.nio.file.Files as JFiles
import java.nio.file.attribute.PosixFilePermission.{OWNER_READ, OWNER_WRITE}

import scala.jdk.CollectionConverters.*

import cats.effect.IO
import weaver.SimpleIOSuite

object CredentialsSuite extends SimpleIOSuite {

  test("tokens are stored per URL, trailing slash ignored, in a file only its owner can read") {
    fs2.io.file.Files[IO].tempDirectory.use { dir =>
      val credentials = Credentials.at(dir / "horizon" / "credentials")
      for {
        empty <- credentials.all
        _     <- credentials.put("https://horizon.example.com/", "hzs_one")
        _     <- credentials.put("http://localhost:8080", "hzs_two")
        _     <- credentials.put("https://horizon.example.com", "hzs_three")
        one   <- credentials.get("https://horizon.example.com")
        _     <- credentials.remove("http://localhost:8080/")
        all   <- credentials.all
        perms <-
          IO.blocking(JFiles.getPosixFilePermissions(credentials.file.toNioPath).asScala.toSet)
      } yield expect.all(
        empty.isEmpty,
        one.contains("hzs_three"),
        all == Map("https://horizon.example.com" -> "hzs_three"),
        perms == Set(OWNER_READ, OWNER_WRITE)
      )
    }
  }
}
