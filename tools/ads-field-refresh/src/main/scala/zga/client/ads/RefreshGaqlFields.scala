package zga.client.ads

import com.google.auth.oauth2.ServiceAccountCredentials
import io.grpc.CallOptions
import io.grpc.Deadline
import zga.client.ads.auth.AdsAuthentication
import zga.client.ads.error.AdsError
import zga.google.ads.services.SearchGoogleAdsFieldsRequest
import zga.google.ads.services.SearchGoogleAdsFieldsResponse
import zio.Console
import zio.Task
import zio.ZIO
import zio.ZIOAppDefault
import zio.stream.ZStream

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import scala.util.Using

/**
 * `adsFieldRefresh/run`
 */
object RefreshGaqlFields extends ZIOAppDefault {

  private def deadline = Deadline.after(60, TimeUnit.SECONDS)

  override def run = ZIO.scoped {
    val path = Path.of("src/main/resources", GaqlFields.resource).toAbsolutePath
    for {
      _ <- Console.printLine(s"Refreshing $path")
      credentials <- ZIO.attemptBlocking {
        val key = Path.of(sys.props("user.home"), ".config", "gcloud", "zga-field-generator.json")
        Using.resource(Files.newInputStream(key))(ServiceAccountCredentials.fromStream(_))
      }
      auth = AdsAuthentication.fromGoogle(credentials, loginCustomerId = None, linkedCustomerId = None)
      channel <- AdsChannel.default
      client = GoogleAdsFieldClient.create(channel, auth, CallOptions.DEFAULT)
      fields <- fetch { request =>
        client.searchGoogleAdsFields(request, Some(deadline)).mapError(AdsError.fromError)
      }
      _ <- ZIO.attemptBlocking {
        val tmp = Files.createTempFile(path.getParent, "selectable-", ".tmp")
        try {
          val _ = Files.writeString(tmp, fields.mkString("", "\n", "\n"))
          val _ = Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
          val _ = Files.deleteIfExists(tmp)
        }
      }
      _ <- Console.printLine(s"Wrote ${fields.size} fields to $path")
    } yield ()
  }

  private[ads] def fetch(search: SearchGoogleAdsFieldsRequest => Task[SearchGoogleAdsFieldsResponse]) = {

    case class Page(token: String, seen: Set[String], count: Long)

    ZStream.paginateChunkZIO(Page(token = "", seen = Set.empty, count = 0)) { page =>
      val request = SearchGoogleAdsFieldsRequest(query = "SELECT name, selectable", pageToken = page.token, pageSize = 1000)
      search(request).flatMap { response =>
        val token = response.nextPageToken
        val count = page.count + response.results.size
        if (page.seen.contains(token)) {
          ZIO.fail(IllegalStateException("repeated page token"))
        } else if (token.isEmpty && count != response.totalResultsCount) {
          ZIO.fail(IllegalStateException(s"received $count of ${response.totalResultsCount} Google Ads metadata rows"))
        } else if (response.results.exists(_.name.forall(_.isEmpty))) {
          ZIO.fail(IllegalArgumentException("missing field name"))
        } else {
          val next = Option.when(token.nonEmpty)(Page(token = token, seen = page.seen + token, count = count))
          ZIO.succeed((response.results, next))
        }
      }
    }
      .filter(_.selectable.contains(true))
      .map(_.name)
      .collectSome
      .filter(_.contains('.')) // exclude resources such as `campaign`, keeping fields such as `campaign.id`
      .runCollect
      .filterOrFail(_.nonEmpty)(IllegalStateException("no selectable Google Ads fields with dotted names"))
      .map(_.toList.distinct.sorted)
  }
}
