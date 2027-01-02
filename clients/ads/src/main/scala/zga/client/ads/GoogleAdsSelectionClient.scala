package zga.client.ads

import io.grpc.CallOptions
import io.grpc.Deadline
import zga.client.ClientCalls
import zga.client.ads.auth.AdsAuthentication
import zga.common.MessageCodec
import zga.common.Selection
import zga.common.Selection.*
import zga.error.Error
import zga.google.ads.services.GoogleAdsRow
import zga.google.ads.services.MetricAttributes
import zga.google.ads.services.SearchGoogleAdsRequest
import zga.google.ads.services.SearchGoogleAdsResponse
import zga.google.ads.services.SearchGoogleAdsStreamRequest
import zga.google.ads.services.SearchGoogleAdsStreamResponse
import zga.google.protobuf.FieldMask
import zio.Chunk
import zio.Trace
import zio.ZIO
import zio.stream.ZStream

import scala.compiletime.summonFrom
import scala.deriving.Mirror

/**
 * The search methods from [[GoogleAdsClient]] that read each row straight into
 * an `A` with a [[zga.common.Selection]], rather than into a `GoogleAdsRow`.
 *
 * Use [[GoogleAdsSelectionClient.select]] to generate a GAQL `SELECT` clause
 * from the selection. Fields omitted from the query decode to their protobuf
 * defaults.
 */
final class GoogleAdsSelectionClient private (channel: AdsChannel, auth: AdsAuthentication, options: CallOptions) {
  import GoogleAdsSelectionClient.*

  private val _options = zga.auth.Credentials.withCallCredentials(options, auth.callCredentials)

  def withAuth(auth: AdsAuthentication): GoogleAdsSelectionClient = new GoogleAdsSelectionClient(channel, auth, options)

  def search[A](
    request: SearchGoogleAdsRequest,
    row: Selection[GoogleAdsRow, A],
    deadline: => Option[Deadline] = None,
  )(using Trace): ZIO[Any, Error, SearchResponse[A]] = ZIO.suspendSucceed {
    val method = GoogleAdsClient.Grpc.METHOD_SEARCH
      .toBuilder(MessageCodec.marshaller[SearchGoogleAdsRequest], SearchResponse.selection(row).marshaller)
      .build()
    ClientCalls.unary(channel.channel, method, callOptions(deadline), GoogleAdsClient.Grpc.ROUTING_SEARCH, request)
  }

  def searchStream[A](
    request: SearchGoogleAdsStreamRequest,
    row: Selection[GoogleAdsRow, A],
    deadline: => Option[Deadline] = None,
  )(using Trace): ZStream[Any, Error, SearchStreamResponse[A]] = ZStream.suspend {
    val method = GoogleAdsClient.Grpc.METHOD_SEARCH_STREAM
      .toBuilder(MessageCodec.marshaller[SearchGoogleAdsStreamRequest], SearchStreamResponse.selection(row).marshaller)
      .build()
    ClientCalls.serverStreaming(channel.channel, method, callOptions(deadline), GoogleAdsClient.Grpc.ROUTING_SEARCH_STREAM, request)
  }

  private def callOptions(deadline: Option[Deadline]) = deadline.fold(_options)(_options.withDeadline(_))
}

object GoogleAdsSelectionClient {

  def create(channel: AdsChannel, auth: AdsAuthentication, options: CallOptions): GoogleAdsSelectionClient =
    new GoogleAdsSelectionClient(channel, auth, options)

  /**
   * The `SELECT` clause of a query for the fields that `row` reads, such as
   * `SELECT campaign.id, metrics.clicks`.
   *
   * Uses [[gaqlFields]] to resolve protobuf paths. Set `validateOnly` in the
   * search request to check that the fields can be queried together with the
   * chosen `FROM` resource.
   */
  def select(row: Selection[GoogleAdsRow, ?]): Either[String, String] =
    gaqlFields(row).map(_.mkString("SELECT ", ", ", ""))

  /**
   * Returns `Left` if a path in `row.fieldPaths` has no selectable equivalent.
   * A message path can resolve to just its selectable fields. Any remaining
   * fields decode to their protobuf defaults. Select a field explicitly with
   * `.?` to require it in the query.
   */
  def gaqlFields(row: Selection[GoogleAdsRow, ?]): Either[String, List[String]] = {
    val fields = row.fieldPaths.foldLeft[Either[String, Vector[String]]](Right(Vector.empty)) { (result, path) =>
      result.flatMap(acc => GaqlFields.expand(path).map(acc ++ _))
    }
    fields.map(GaqlFields.removeRedundantFields)
  }

  case class SearchResponse[+A](
    results: Chunk[A],
    nextPageToken: String,
    totalResultsCount: Long,
    fieldMask: Option[FieldMask],
    summaryRow: Option[A],
    queryResourceConsumption: Long,
    metricAttributes: Chunk[MetricAttributes],
  )
  object SearchResponse {
    sameFields[SearchResponse[GoogleAdsRow], SearchGoogleAdsResponse]

    private[ads] def selection[A](row: Selection[GoogleAdsRow, A]) = Selection[SearchGoogleAdsResponse] { response =>
      apply(
        results = response.results.as(row),
        nextPageToken = response.nextPageToken,
        totalResultsCount = response.totalResultsCount,
        fieldMask = response.fieldMask,
        summaryRow = response.summaryRow.as(row),
        queryResourceConsumption = response.queryResourceConsumption,
        metricAttributes = response.metricAttributes,
      )
    }
  }

  case class SearchStreamResponse[+A](
    results: Chunk[A],
    fieldMask: Option[FieldMask],
    summaryRow: Option[A],
    requestId: String,
    queryResourceConsumption: Long,
    metricAttributes: Chunk[MetricAttributes],
  )
  object SearchStreamResponse {
    sameFields[SearchStreamResponse[GoogleAdsRow], SearchGoogleAdsStreamResponse]

    private[ads] def selection[A](row: Selection[GoogleAdsRow, A]) = Selection[SearchGoogleAdsStreamResponse] { response =>
      apply(
        results = response.results.as(row),
        fieldMask = response.fieldMask,
        summaryRow = response.summaryRow.as(row),
        requestId = response.requestId,
        queryResourceConsumption = response.queryResourceConsumption,
        metricAttributes = response.metricAttributes,
      )
    }
  }

  private inline def sameFields[A, B](using ma: Mirror.ProductOf[A], mb: Mirror.ProductOf[B]): Unit = {
    summonFrom { case _: (ma.MirroredElemTypes =:= mb.MirroredElemTypes) => () }
    summonFrom { case _: (ma.MirroredElemLabels =:= mb.MirroredElemLabels) => () }
  }
}
