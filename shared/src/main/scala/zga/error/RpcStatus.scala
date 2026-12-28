package zga.error

import com.google.protobuf.ByteString
import io.grpc.Metadata
import zga.common.MessageCodec
import zio.Chunk
import zio.ChunkBuilder

import java.time.Duration
import scala.util.Try
import scala.util.control.NonFatal

case class RpcStatus(
  code: Int,
  message: String,
  details: Chunk[RpcStatus.Details],
  unparseableDetails: Chunk[(zga.google.protobuf.Any, Throwable)],
)
object RpcStatus {

  sealed trait Details
  object Details {

    case class BadRequest(
      fieldViolations: Chunk[BadRequest.FieldViolation],
    ) extends Details
    object BadRequest {
      case class FieldViolation(
        field: String,
        description: String,
      )
    }

    case class DebugInfo(
      detail: String,
      stackEntries: Chunk[String],
    ) extends Details

    case class ErrorInfo(
      reason: String,
      domain: String,
      metadata: Map[String, String],
    ) extends Details

    case class Help(
      links: Chunk[Help.Link],
    ) extends Details
    object Help {
      case class Link(
        url: String,
        description: String,
      )
    }

    case class LocalizedMessage(
      locale: String,
      message: String,
    ) extends Details

    case class PreconditionFailure(
      violations: Chunk[PreconditionFailure.Violation],
    ) extends Details
    object PreconditionFailure {
      case class Violation(
        `type`: String,
        subject: String,
        description: String,
      )
    }

    case class QuotaFailure(
      violations: Chunk[QuotaFailure.Violation],
    ) extends Details
    object QuotaFailure {
      case class Violation(
        subject: String,
        description: String,
      )
    }

    case class RequestInfo(
      requestId: String,
      servingData: String,
    ) extends Details

    case class ResourceInfo(
      resourceType: String,
      resourceName: String,
      owner: String,
      description: String,
    ) extends Details

    case class RetryInfo(
      retryDelay: Option[Duration],
    ) extends Details

    def from(a: zga.google.protobuf.Any): Either[Throwable, Details] = {
      decoderFor(a.typeUrl) match {
        case None => Left(UnhandledTypeUrlException(a.typeUrl))
        case Some(decoder) =>
          val size = if (a.value == null) 0 else a.value.size()
          if (size > MaxStatusBytes) {
            Left(DetailTooLargeException(typeUrl = a.typeUrl, size = size, maxSize = MaxStatusBytes))
          } else {
            runDecoder(decoder, a.value)
          }
      }
    }

    private[error] def decoderFor(typeUrl: String): Option[ByteString => Either[Throwable, Details]] = {
      if (typeUrl == null) None
      else {
        // Compare only the suffix after the last "/" so that a custom type url
        // prefix (e.g. a proxy rewriting "type.googleapis.com") still matches.
        decoders.get(typeUrl.substring(typeUrl.lastIndexOf('/') + 1))
      }
    }

    private[error] def runDecoder(decoder: ByteString => Either[Throwable, Details], value: ByteString) = try {
      decoder(value)
    } catch { case NonFatal(e) => Left(e) }

    private val decoders = Map[String, ByteString => Either[Throwable, Details]](
      "google.rpc.BadRequest" -> decode(MessageCodec[zga.google.rpc.BadRequest]) { badRequest =>
        BadRequest(badRequest.fieldViolations.take(MaxDetailElements).map { v =>
          BadRequest.FieldViolation(
            field = v.field,
            description = v.description,
          )
        })
      },
      "google.rpc.DebugInfo" -> decode(MessageCodec[zga.google.rpc.DebugInfo]) { debugInfo =>
        DebugInfo(
          detail = debugInfo.detail,
          stackEntries = capChunk(debugInfo.stackEntries),
        )
      },
      "google.rpc.ErrorInfo" -> decode(MessageCodec[zga.google.rpc.ErrorInfo]) { errorInfo =>
        ErrorInfo(
          reason = errorInfo.reason,
          domain = errorInfo.domain,
          metadata = errorInfo.metadata.take(MaxDetailElements),
        )
      },
      "google.rpc.Help" -> decode(MessageCodec[zga.google.rpc.Help]) { help =>
        Help(help.links.take(MaxDetailElements).map { link =>
          Help.Link(
            url = link.url,
            description = link.description,
          )
        })
      },
      "google.rpc.LocalizedMessage" -> decode(MessageCodec[zga.google.rpc.LocalizedMessage]) { localizedMessage =>
        LocalizedMessage(
          locale = localizedMessage.locale,
          message = localizedMessage.message,
        )
      },
      "google.rpc.PreconditionFailure" -> decode(MessageCodec[zga.google.rpc.PreconditionFailure]) { preconditionFailure =>
        PreconditionFailure(preconditionFailure.violations.take(MaxDetailElements).map { v =>
          PreconditionFailure.Violation(
            `type` = v.`type`,
            subject = v.subject,
            description = v.description,
          )
        })
      },
      "google.rpc.QuotaFailure" -> decode(MessageCodec[zga.google.rpc.QuotaFailure]) { quotaFailure =>
        QuotaFailure(quotaFailure.violations.take(MaxDetailElements).map { v =>
          QuotaFailure.Violation(
            subject = v.subject,
            description = v.description,
          )
        })
      },
      "google.rpc.RequestInfo" -> decode(MessageCodec[zga.google.rpc.RequestInfo]) { requestInfo =>
        RequestInfo(
          requestId = requestInfo.requestId,
          servingData = requestInfo.servingData,
        )
      },
      "google.rpc.ResourceInfo" -> decode(MessageCodec[zga.google.rpc.ResourceInfo]) { resourceInfo =>
        ResourceInfo(
          resourceType = resourceInfo.resourceType,
          resourceName = resourceInfo.resourceName,
          owner = resourceInfo.owner,
          description = resourceInfo.description,
        )
      },
      "google.rpc.RetryInfo" -> decode(MessageCodec[zga.google.rpc.RetryInfo]) { retryInfo =>
        RetryInfo(retryInfo.retryDelay)
      },
    )

    private def decode[A](codec: MessageCodec[A])(convert: A => Details): ByteString => Either[Throwable, Details] = {
      bytes => codec.safeParseFrom(bytes).map(convert)
    }

    // Copy into a fresh chunk when truncating so a `Chunk.Slice` cannot keep
    // a much larger decoded backing array reachable.
    private def capChunk(values: Chunk[String]): Chunk[String] = {
      if (values.length <= MaxDetailElements) values
      else Chunk.fromArray(values.take(MaxDetailElements).toArray)
    }
  }

  private val RpcStatusKey = Metadata.Key.of("grpc-status-details-bin", Metadata.BINARY_BYTE_MARSHALLER)

  private[error] val MaxStatusBytes = 64 * 1024
  private[error] val MaxDetails = 20
  private[error] val MaxDetailElements = 100
  private[error] val MaxUnparseableDetails = 20
  private[error] val MaxParseFailures = 10

  def fromTrailers(trailers: Metadata): Option[RpcStatus] = for {
    metadata <- Option(trailers)
    data <- Option(metadata.get(RpcStatusKey))
    if data.length <= MaxStatusBytes
    status <- Try(zga.google.rpc.Status.messageCodec.parseFrom(data)).toOption
    (unparseableDetails, details) = partitionDetails(status.details)
  } yield RpcStatus(code = status.code, message = status.message, details = details, unparseableDetails = unparseableDetails)

  private[error] def partitionDetails(rawDetails: Chunk[zga.google.protobuf.Any]) = {
    if (rawDetails.isEmpty) {
      (Chunk.empty, Chunk.empty)
    } else {
      val parsed = ChunkBuilder.make[Details]()
      val unparseable = ChunkBuilder.make[(zga.google.protobuf.Any, Throwable)]()
      var parsedCount = 0
      var decodedBytes = 0
      var unparseableCount = 0
      var parseFailures = 0

      def recordUnparseable(a: zga.google.protobuf.Any, err: Throwable): Unit = {
        if (unparseableCount < MaxUnparseableDetails) {
          val _ = unparseable.addOne((a, err))
          unparseableCount += 1
        }
      }

      val len = rawDetails.length
      var i = 0
      while (i < len && parsedCount < MaxDetails && parseFailures < MaxParseFailures) {
        val a = rawDetails(i)
        Details.decoderFor(a.typeUrl) match {
          case None =>
            recordUnparseable(a, UnhandledTypeUrlException(a.typeUrl))
          case Some(decoder) =>
            val size = if (a.value == null) 0 else a.value.size()
            val remainingBytes = MaxStatusBytes - decodedBytes
            if (size > remainingBytes) {
              parseFailures += 1
              recordUnparseable(a, DetailTooLargeException(typeUrl = a.typeUrl, size = size, maxSize = remainingBytes))
            } else {
              decodedBytes += size
              Details.runDecoder(decoder, a.value) match {
                case Right(detail) =>
                  val _ = parsed.addOne(detail)
                  parsedCount += 1
                case Left(err) =>
                  parseFailures += 1
                  recordUnparseable(a, err)
              }
            }
        }
        i += 1
      }
      (unparseable.result(), parsed.result())
    }
  }

  private[error] case class UnhandledTypeUrlException(typeUrl: String) extends IllegalArgumentException {
    override def getMessage = s"Unhandled Google type url: $typeUrl"
    override def fillInStackTrace() = this
    override def toString = super.toString
  }

  private[error] case class DetailTooLargeException(typeUrl: String, size: Int, maxSize: Int) extends IllegalArgumentException {
    override def getMessage = s"Google status detail too large for $typeUrl: $size bytes (max $maxSize)"
    override def fillInStackTrace() = this
    override def toString = super.toString
  }
}
