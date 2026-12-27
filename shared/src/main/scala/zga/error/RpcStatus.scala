package zga.error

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
      parseKnown(a).getOrElse(Left(UnhandledTypeUrlException(a.typeUrl)))
    }

    private[error] def parseKnown(a: zga.google.protobuf.Any): Option[Either[Throwable, Details]] = try {
      // Compare only the suffix after the last "/" so that a custom type url
      // prefix (e.g. a proxy rewriting "type.googleapis.com") still matches.
      val typeUrl = a.typeUrl.substring(a.typeUrl.lastIndexOf('/') + 1)
      typeUrl match {
        case "google.rpc.BadRequest" =>
          Some(MessageCodec[zga.google.rpc.BadRequest].safeParseFrom(a.value).map { badRequest =>
            BadRequest(badRequest.fieldViolations.map { v =>
              BadRequest.FieldViolation(
                field = v.field,
                description = v.description,
              )
            })
          })

        case "google.rpc.DebugInfo" =>
          Some(MessageCodec[zga.google.rpc.DebugInfo].safeParseFrom(a.value).map { debugInfo =>
            DebugInfo(
              detail = debugInfo.detail,
              stackEntries = debugInfo.stackEntries,
            )
          })

        case "google.rpc.ErrorInfo" =>
          Some(MessageCodec[zga.google.rpc.ErrorInfo].safeParseFrom(a.value).map { errorInfo =>
            ErrorInfo(
              reason = errorInfo.reason,
              domain = errorInfo.domain,
              metadata = errorInfo.metadata,
            )
          })

        case "google.rpc.Help" =>
          Some(MessageCodec[zga.google.rpc.Help].safeParseFrom(a.value).map { help =>
            Help(help.links.map { link =>
              Help.Link(
                url = link.url,
                description = link.description,
              )
            })
          })

        case "google.rpc.LocalizedMessage" =>
          Some(MessageCodec[zga.google.rpc.LocalizedMessage].safeParseFrom(a.value).map { localizedMessage =>
            LocalizedMessage(
              locale = localizedMessage.locale,
              message = localizedMessage.message,
            )
          })

        case "google.rpc.PreconditionFailure" =>
          Some(MessageCodec[zga.google.rpc.PreconditionFailure].safeParseFrom(a.value).map { preconditionFailure =>
            PreconditionFailure(preconditionFailure.violations.map { v =>
              PreconditionFailure.Violation(
                `type` = v.`type`,
                subject = v.subject,
                description = v.description,
              )
            })
          })

        case "google.rpc.QuotaFailure" =>
          Some(MessageCodec[zga.google.rpc.QuotaFailure].safeParseFrom(a.value).map { quotaFailure =>
            QuotaFailure(quotaFailure.violations.map { v =>
              QuotaFailure.Violation(
                subject = v.subject,
                description = v.description,
              )
            })
          })

        case "google.rpc.RequestInfo" =>
          Some(MessageCodec[zga.google.rpc.RequestInfo].safeParseFrom(a.value).map { requestInfo =>
            RequestInfo(
              requestId = requestInfo.requestId,
              servingData = requestInfo.servingData,
            )
          })

        case "google.rpc.ResourceInfo" =>
          Some(MessageCodec[zga.google.rpc.ResourceInfo].safeParseFrom(a.value).map { resourceInfo =>
            ResourceInfo(
              resourceType = resourceInfo.resourceType,
              resourceName = resourceInfo.resourceName,
              owner = resourceInfo.owner,
              description = resourceInfo.description,
            )
          })

        case "google.rpc.RetryInfo" =>
          Some(MessageCodec[zga.google.rpc.RetryInfo].safeParseFrom(a.value).map { retryInfo =>
            RetryInfo(retryInfo.retryDelay)
          })

        case _ =>
          None
      }
    } catch { case NonFatal(e) => Some(Left(e)) }
  }

  private val RpcStatusKey = Metadata.Key.of("grpc-status-details-bin", Metadata.BINARY_BYTE_MARSHALLER)

  def fromTrailers(trailers: Metadata): Option[RpcStatus] = for {
    metadata <- Option(trailers)
    data <- Option(metadata.get(RpcStatusKey))
    status <- Try(zga.google.rpc.Status.messageCodec.parseFrom(data)).toOption
    (unparseableDetails, details) = partitionDetails(status.details)
  } yield RpcStatus(code = status.code, message = status.message, details = details, unparseableDetails = unparseableDetails)

  private[error] val MaxUnparseableDetails = 100

  private[error] def partitionDetails(rawDetails: Chunk[zga.google.protobuf.Any]) = {
    if (rawDetails.isEmpty) {
      (Chunk.empty, Chunk.empty)
    } else {
      val parsed = ChunkBuilder.make[Details]()
      val unparseable = ChunkBuilder.make[(zga.google.protobuf.Any, Throwable)]()
      var unparseableCount = 0
      var parseFailures = 0
      val len = rawDetails.length
      var i = 0
      while (i < len && parseFailures < MaxUnparseableDetails) {
        val a = rawDetails(i)
        Details.parseKnown(a) match {
          case Some(Right(detail)) =>
            val _ = parsed.addOne(detail)
          case Some(Left(err)) =>
            parseFailures += 1
            if (unparseableCount < MaxUnparseableDetails) {
              val _ = unparseable.addOne((a, err))
              unparseableCount += 1
            }
          case None =>
            if (unparseableCount < MaxUnparseableDetails) {
              val _ = unparseable.addOne((a, UnhandledTypeUrlException(a.typeUrl)))
              unparseableCount += 1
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
}
