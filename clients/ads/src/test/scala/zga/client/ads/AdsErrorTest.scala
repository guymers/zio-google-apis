package zga.client.ads

import io.grpc.Metadata
import zga.client.ads.error.AdsError
import zga.google.ads.errors.GoogleAdsError
import zga.google.ads.errors.GoogleAdsFailure
import zio.Chunk
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object AdsErrorTest extends ZIOSpecDefault {

  override val spec = suite("AdsError")(
    test("extract failure from metadata") {
      val failure = GoogleAdsFailure(errors = Chunk(GoogleAdsError(message = "custom")))
      val trailers = new Metadata()
      val key = Metadata.Key.of("google.ads.googleads.v26.errors.googleadsfailure-bin", Metadata.BINARY_BYTE_MARSHALLER)
      trailers.put(key, GoogleAdsFailure.messageCodec.toByteArray(failure))

      val error = zga.error.Error.InvalidArgument(
        description = None,
        cause = None,
        details = Chunk.empty,
        unparseableDetails = Chunk.empty,
        trailers = trailers,
      )
      assertTrue(AdsError.fromError(error) == AdsError.Failure(failure, error))
    },
    test("preserves the parse exception as the cause of an unparseable failure") {
      val trailers = new Metadata()
      val key = Metadata.Key.of("google.ads.googleads.v26.errors.googleadsfailure-bin", Metadata.BINARY_BYTE_MARSHALLER)
      trailers.put(key, Array[Byte](0x0a, 0x05))

      val error = zga.error.Error.InvalidArgument(
        description = None,
        cause = None,
        details = Chunk.empty,
        unparseableDetails = Chunk.empty,
        trailers = trailers,
      )
      val originalCause = new RuntimeException("rpc cause")
      val errorWithCause = error.copy(cause = Some(originalCause))

      (AdsError.fromError(error), AdsError.fromError(errorWithCause)) match {
        case (u1 @ AdsError.Unparseable(_, parseError), u2 @ AdsError.Unparseable(_, _)) =>
          assertTrue(u1.getCause eq parseError) &&
          assertTrue(u2.getCause eq originalCause)
        case other =>
          assertTrue(other == null)
      }
    },
  )
}
