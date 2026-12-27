package zga.error

import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import io.grpc.Metadata
import io.grpc.Status
import zga.common.MessageCodec
import zio.Chunk
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.io.ByteArrayOutputStream

object RpcStatusTest extends ZIOSpecDefault {

  private val statusKey = Metadata.Key.of("grpc-status-details-bin", Metadata.BINARY_BYTE_MARSHALLER)

  private val quotaFailure = zga.google.rpc.QuotaFailure(
    violations = Chunk(
      zga.google.rpc.QuotaFailure.Violation(subject = "project:test", description = "quota exceeded"),
    ),
  )

  private val quotaFailureDetails = RpcStatus.Details.QuotaFailure(
    Chunk(RpcStatus.Details.QuotaFailure.Violation(subject = "project:test", description = "quota exceeded")),
  )

  override val spec = suite("RpcStatus")(
    test("parses details from the generated google.rpc messages") {
      val status = zga.google.rpc.Status(
        code = 8,
        message = "resource exhausted",
        details = Chunk(pack("type.googleapis.com/google.rpc.QuotaFailure", quotaFailure)),
      )

      val expected = RpcStatus(
        code = 8,
        message = "resource exhausted",
        details = Chunk(quotaFailureDetails),
        unparseableDetails = Chunk.empty,
      )

      assertTrue(RpcStatus.fromTrailers(trailers(status)) == Some(expected))
    },
    test("matches a type url with a custom prefix") {
      val status = zga.google.rpc.Status(
        code = 8,
        message = "resource exhausted",
        details = Chunk(pack("https://example.com/google.rpc.QuotaFailure", quotaFailure)),
      )

      assertTrue(RpcStatus.fromTrailers(trailers(status)).map(_.details) == Some(Chunk(quotaFailureDetails)))
    },
    test("matches a type url with no prefix") {
      val status = zga.google.rpc.Status(
        code = 8,
        message = "resource exhausted",
        details = Chunk(pack("google.rpc.QuotaFailure", quotaFailure)),
      )

      assertTrue(RpcStatus.fromTrailers(trailers(status)).map(_.details) == Some(Chunk(quotaFailureDetails)))
    },
    test("keeps details it cannot parse without capturing a stack trace") {
      val detail = zga.google.protobuf.Any(typeUrl = "type.googleapis.com/example.Unknown", value = ByteString.EMPTY)
      val status = zga.google.rpc.Status(
        code = 3,
        message = "invalid",
        details = Chunk(detail),
      )

      val expectedError = RpcStatus.UnhandledTypeUrlException("type.googleapis.com/example.Unknown")
      val expectedStatus = RpcStatus(
        code = 3,
        message = "invalid",
        details = Chunk.empty,
        unparseableDetails = Chunk((detail, expectedError)),
      )

      assertTrue(RpcStatus.fromTrailers(trailers(status)) == Some(expectedStatus)) &&
      assertTrue(RpcStatus.Details.from(detail) == Left(expectedError)) &&
      assertTrue(expectedError.getMessage == "Unhandled Google type url: type.googleapis.com/example.Unknown") &&
      assertTrue(expectedError.getStackTrace.isEmpty)
    },
    test("bounds unrecognized details while still parsing later known details") {
      val count = RpcStatus.MaxUnparseableDetails + 10_000
      val raw = encode { output =>
        output.writeInt32(1, 8)
        output.writeString(2, "resource exhausted")
        var i = 0
        while (i < count) {
          // 2-byte empty Any (0x1A 0x00)
          output.writeRawByte(0x1a)
          output.writeRawByte(0x00)
          i += 1
        }
        val packed = pack("type.googleapis.com/google.rpc.QuotaFailure", quotaFailure)
        output.writeByteArray(3, summon[MessageCodec[zga.google.protobuf.Any]].toByteArray(packed))
      }
      val metadata = new Metadata()
      metadata.put(statusKey, raw)

      val rpcStatus = RpcStatus.fromTrailers(metadata)

      assertTrue(rpcStatus.map(_.details) == Some(Chunk(quotaFailureDetails))) &&
      assertTrue(rpcStatus.map(_.unparseableDetails.length) == Some(RpcStatus.MaxUnparseableDetails)) &&
      assertTrue(rpcStatus.exists(_.unparseableDetails.forall(_._2.getStackTrace.isEmpty)))
    },
    test("bounds repeated malformed known details") {
      val malformed = zga.google.protobuf.Any(
        typeUrl = "google.rpc.Help",
        value = ByteString.copyFrom(Array[Byte](0x08)),
      )
      val status = zga.google.rpc.Status(
        code = 3,
        message = "invalid",
        details = Chunk.fill(RpcStatus.MaxUnparseableDetails + 500)(malformed),
      )

      val rpcStatus = RpcStatus.fromTrailers(trailers(status))

      assertTrue(rpcStatus.map(_.details) == Some(Chunk.empty)) &&
      assertTrue(rpcStatus.map(_.unparseableDetails.length) == Some(RpcStatus.MaxUnparseableDetails))
    },
    test("keeps a detail that cannot be converted without failing the whole status") {
      // `Long.MaxValue` seconds with a full second of nanos overflows the
      // seconds arithmetic when the delay is converted to a `java.time.Duration`
      val retryInfo = encode { output =>
        output.writeMessage(
          1,
          com.google.protobuf.Duration.newBuilder.setSeconds(Long.MaxValue).setNanos(1_000_000_000).build(),
        )
      }
      val status = zga.google.rpc.Status(
        code = 8,
        message = "resource exhausted",
        details = Chunk(
          zga.google.protobuf.Any(
            typeUrl = "type.googleapis.com/google.rpc.RetryInfo",
            value = ByteString.copyFrom(retryInfo),
          ),
        ),
      )

      val rpcStatus = RpcStatus.fromTrailers(trailers(status))

      assertTrue(rpcStatus.map(_.details) == Some(Chunk.empty)) &&
      assertTrue(rpcStatus.map(_.unparseableDetails.length) == Some(1))
    },
    test("ignores a malformed status header") {
      val trailers = new Metadata()
      trailers.put(statusKey, Array[Byte](0x08))

      assertTrue(RpcStatus.fromTrailers(trailers).isEmpty)
    },
    test("has no status when the header is absent") {
      assertTrue(RpcStatus.fromTrailers(new Metadata()).isEmpty)
    },
    test("has no status when trailers are null") {
      assertTrue(RpcStatus.fromTrailers(null).isEmpty)
    },
    test("handles null trailers in Error.fromStatusAndTrailers") {
      val error = Error.fromStatusAndTrailers(Status.UNAVAILABLE.withDescription("down"), null).failureOption

      assertTrue(error.map(_.code) == Some(Status.Code.UNAVAILABLE)) &&
      assertTrue(error.flatMap(_.description) == Some("down")) &&
      assertTrue(error.exists(_.trailers != null)) &&
      assertTrue(error.exists(_.trailers.keys().isEmpty))
    },
    test("exposes trailers and details on the base error type") {
      val status = zga.google.rpc.Status(
        code = 8,
        message = "resource exhausted",
        details = Chunk(pack("type.googleapis.com/google.rpc.QuotaFailure", quotaFailure)),
      )
      val rpcTrailers = trailers(status)

      val error = Error.fromStatusAndTrailers(Status.RESOURCE_EXHAUSTED, rpcTrailers).failureOption

      assertTrue(error.map(_.code) == Some(Status.Code.RESOURCE_EXHAUSTED)) &&
      assertTrue(error.map(_.details) == Some(Chunk(quotaFailureDetails))) &&
      assertTrue(error.map(_.unparseableDetails) == Some(Chunk.empty)) &&
      assertTrue(error.exists(_.trailers.get(statusKey) != null))
    },
  )

  private def pack[A](typeUrl: String, value: A)(using messageCodec: MessageCodec[A]) =
    zga.google.protobuf.Any(typeUrl = typeUrl, value = ByteString.copyFrom(messageCodec.toByteArray(value)))

  private def encode(write: CodedOutputStream => Unit): Array[Byte] = {
    val buffer = new ByteArrayOutputStream()
    val output = CodedOutputStream.newInstance(buffer)
    write(output)
    output.flush()
    buffer.toByteArray
  }

  private def trailers(status: zga.google.rpc.Status) = {
    val trailers = new Metadata()
    trailers.put(statusKey, summon[MessageCodec[zga.google.rpc.Status]].toByteArray(status))
    trailers
  }
}
