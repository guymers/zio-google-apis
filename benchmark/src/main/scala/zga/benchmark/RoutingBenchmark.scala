package zga.benchmark

import org.openjdk.jmh.annotations.*
import zga.benchmark.RoutingBenchmark.RoutingState
import zga.client.Routing

import java.util.concurrent.TimeUnit

/**
 * Extracting and percent-encoding the `x-goog-request-params` header from a
 * request on every routed RPC.
 */
@State(Scope.Thread)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
class RoutingBenchmark {

  @Benchmark
  def wholeField(state: RoutingState): Option[String] = {
    Routing.requestParams(state.spannerRequest, state.wholeFieldParams)
  }

  @Benchmark
  def pathTemplate(state: RoutingState): Option[String] = {
    Routing.requestParams(state.storageRequest, state.pathTemplateParams)
  }

  @Benchmark
  def multipleParameters(state: RoutingState): Option[String] = {
    Routing.requestParams(state.storageRequest, state.multipleParams)
  }
}

object RoutingBenchmark {

  case class SpannerRequest(session: String)

  case class StorageRequest(
    bucket: String,
    uploadId: String,
    routingToken: String,
  )

  @State(Scope.Benchmark)
  class RoutingState {

    private val single = Routing.Segment.Single
    private val multi = Routing.Segment.Multi
    private def literal(value: String): Routing.Segment = Routing.Segment.Literal(value)
    private def variable(name: String, pattern: Routing.Segment*): Routing.Segment = {
      Routing.Segment.Variable(name, pattern.toList)
    }
    private def template(segments: Routing.Segment*): Routing.Template = Routing.Template(segments.toList)

    private val wholeBucket = template(variable("bucket", multi))
    private val bucketFromUploadId = template(
      variable("bucket", literal("projects"), single, literal("buckets"), single),
      multi,
    )
    private val routingTokenTemplate = template(variable("routing_token", multi))

    private[benchmark] val spannerRequest = SpannerRequest(
      session = "projects/my-project/instances/my-instance/databases/my-database/sessions/abc123def456",
    )

    private[benchmark] val storageRequest = StorageRequest(
      bucket = "projects/_/buckets/my-bucket",
      uploadId = "projects/_/buckets/my-bucket/uploads/2026/12/object-part-1",
      routingToken = "region:us-central1/token=abc+123",
    )

    private[benchmark] val wholeFieldParams: List[Routing.Parameter[SpannerRequest]] = List(
      Routing.parameter("session", (r: SpannerRequest) => Some(r.session)),
    )

    private[benchmark] val pathTemplateParams: List[Routing.Parameter[StorageRequest]] = List(
      Routing.parameter(bucketFromUploadId, (r: StorageRequest) => Some(r.uploadId)),
    )

    // mirrors Storage's BidiWriteObject routing: fallback bucket, more specific
    // upload_id bucket extraction (last-one-wins), and a routing_token param
    private[benchmark] val multipleParams: List[Routing.Parameter[StorageRequest]] = List(
      Routing.parameter(wholeBucket, (r: StorageRequest) => Some(r.bucket)),
      Routing.parameter(bucketFromUploadId, (r: StorageRequest) => Some(r.uploadId)),
      Routing.parameter(routingTokenTemplate, (r: StorageRequest) => Some(r.routingToken)),
    )

    @Setup(Level.Trial)
    def verifyExtraction(): Unit = {
      val expectedWhole = Some("session=projects%2Fmy-project%2Finstances%2Fmy-instance%2Fdatabases%2Fmy-database%2Fsessions%2Fabc123def456")
      if (Routing.requestParams(spannerRequest, wholeFieldParams) != expectedWhole) {
        throw IllegalStateException("wholeField routing params did not match expected value")
      }

      val expectedTemplate = Some("bucket=projects%2F_%2Fbuckets%2Fmy-bucket")
      if (Routing.requestParams(storageRequest, pathTemplateParams) != expectedTemplate) {
        throw IllegalStateException("pathTemplate routing params did not match expected value")
      }

      val expectedMultiple = Some("bucket=projects%2F_%2Fbuckets%2Fmy-bucket&routing_token=region%3Aus-central1%2Ftoken%3Dabc%2B123")
      if (Routing.requestParams(storageRequest, multipleParams) != expectedMultiple) {
        throw IllegalStateException("multipleParameters routing params did not match expected value")
      }
    }
  }
}
