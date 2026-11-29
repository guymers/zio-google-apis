package zga.auth

import com.google.auth.Credentials as GoogleAuthCredentials
import com.google.auth.RequestMetadataCallback
import com.google.auth.Retryable
import com.google.auth.oauth2.GoogleCredentials
import io.grpc.Metadata
import io.grpc.Status
import zio.Trace
import zio.ZIO

import java.net.URI
import java.util.Base64
import scala.util.control.NonFatal

object Credentials {

  def defaultGoogleCredentials: ZIO[Any, Throwable, GoogleCredentials] = ZIO.attemptBlocking {
    GoogleCredentials.getApplicationDefault()
  }

  def create(credentials: GoogleAuthCredentials, scopes: List[String]): Credentials = {

    // https://github.com/googleapis/google-cloud-java/blob/gax/v2.86.0/sdk-platform-java/gax-java/gax/src/main/java/com/google/api/gax/core/GoogleCredentialsProvider.java#L96
    val cred = credentials match {
      case c: GoogleCredentials if c.createScopedRequired() => c.createScoped(scopes*)
      case c => c
    }
    new Credentials(cred)
  }

  def parseServiceUri(authority: String, serviceName: String): Either[Status, URI] = {
    // https://github.com/grpc/grpc-java/blob/v1.83.1/auth/src/main/java/io/grpc/auth/GoogleAuthLibraryCallCredentials.java#L165
    val uri =
      try Right(new URI("https", authority, s"/$serviceName", null, null))
      catch {
        case NonFatal(t) =>
          Left(Status.UNAUTHENTICATED.withDescription("Unable to construct service URI for auth").withCause(t))
      }
    uri.flatMap { u =>
      if (u.getPort == 443) {
        try Right(new URI(u.getScheme, u.getUserInfo, u.getHost, -1, u.getPath, u.getQuery, u.getFragment))
        catch {
          case NonFatal(t) =>
            Left(Status.UNAUTHENTICATED.withDescription("Unable to construct service URI after removing port").withCause(t))
        }
      } else {
        Right(u)
      }
    }
  }

  def serviceUri(authority: String, serviceName: String)(using Trace): ZIO[Any, Status, URI] = {
    ZIO.suspendSucceed(ZIO.fromEither(parseServiceUri(authority, serviceName)))
  }
}

final class Credentials(credentials: GoogleAuthCredentials) {

  def headers(uri: URI)(using Trace): ZIO[Any, Status, Metadata] = {
    ZIO.blockingExecutor.flatMap { blockingExecutor =>
      ZIO.async[Any, Status, Metadata] { cb =>
        val callback = new RequestMetadataCallback {
          override def onSuccess(metadata: java.util.Map[String, java.util.List[String]]) = {
            cb(ZIO.attempt(toHeaders(metadata)).mapError(mapError))
          }
          override def onFailure(exception: Throwable) = {
            cb(ZIO.fail(mapError(exception)))
          }
        }
        try {
          credentials.getRequestMetadata(uri, blockingExecutor.asJava, callback)
        } catch {
          case NonFatal(t) => cb(ZIO.fail(mapError(t)))
        }
      }
    }
  }

  // https://github.com/grpc/grpc-java/blob/v1.83.1/auth/src/main/java/io/grpc/auth/GoogleAuthLibraryCallCredentials.java#L148
  private def mapError(t: Throwable): Status = t match {
    case e: Retryable if e.isRetryable =>
      Status.UNAVAILABLE
        .withDescription("Credentials failed to obtain metadata")
        .withCause(e)
    case other =>
      Status.UNAUTHENTICATED
        .withDescription("Failed computing credential metadata")
        .withCause(other)
  }

  // https://github.com/grpc/grpc-java/blob/v1.83.1/auth/src/main/java/io/grpc/auth/GoogleAuthLibraryCallCredentials.java#L195
  private def toHeaders(metadata: java.util.Map[String, java.util.List[String]]): Metadata = {
    val headers = new Metadata()
    if (metadata != null) {
      metadata.forEach { case (key, values) =>
        if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
          val headerKey = Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER)
          values.forEach { value =>
            headers.put(headerKey, Base64.getDecoder.decode(value))
          }
        } else {
          val headerKey = Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER)
          values.forEach { value =>
            headers.put(headerKey, value)
          }
        }
      }
    }
    headers
  }
}
