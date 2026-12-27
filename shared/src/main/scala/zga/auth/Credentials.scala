package zga.auth

import com.google.auth.ApiKeyCredentials
import com.google.auth.Credentials as GoogleAuthCredentials
import com.google.auth.RequestMetadataCallback
import com.google.auth.Retryable
import com.google.auth.oauth2.GoogleCredentials
import com.google.auth.oauth2.JwtCredentials
import com.google.auth.oauth2.OAuth2Credentials
import com.google.auth.oauth2.ServiceAccountJwtAccessCredentials
import io.grpc.CallCredentials
import io.grpc.CallOptions
import io.grpc.CompositeCallCredentials
import io.grpc.Metadata
import io.grpc.SecurityLevel
import io.grpc.Status
import zio.ZIO

import java.net.URI
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NonFatal

object Credentials {

  private final class CachedHeaders(
    val metadata: java.util.Map[String, java.util.List[String]] | Null,
    val headers: Metadata,
  )

  def defaultGoogleCredentials: ZIO[Any, Throwable, GoogleCredentials] = ZIO.attemptBlocking {
    GoogleCredentials.getApplicationDefault()
  }

  /**
   * Wraps `credentials` as [[Credentials]], applying `scopes` only when
   * `credentials` is a [[com.google.auth.oauth2.GoogleCredentials]] whose
   * `createScopedRequired()` returns `true`.
   *
   * Any other credential is used unchanged and `scopes` is ignored. This
   * matches `gax-java`'s `GoogleCredentialsProvider` so that broad client
   * default scopes do not widen or override credentials that were already
   * scoped.
   *
   * Do not rely on `scopes` to restrict a credential whose
   * `createScopedRequired()` is `false`; narrow the credential before passing
   * it (for example, via `GoogleCredentials.createScoped` where supported) or
   * use a credential already restricted to the desired scopes.
   */
  def create(credentials: GoogleAuthCredentials, scopes: List[String]): Credentials = {

    // https://github.com/googleapis/google-cloud-java/blob/gax/v2.86.0/sdk-platform-java/gax-java/gax/src/main/java/com/google/api/gax/core/GoogleCredentialsProvider.java#L96
    val cred = credentials match {
      case c: GoogleCredentials if c.createScopedRequired() => c.createScoped(scopes*)
      case c => c
    }
    new Credentials(cred)
  }

  private val AuthorizationKey = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

  /**
   * Attaches `credentials` to `options`, composing with any call credentials
   * already present on `options`.
   *
   * When `options` already holds call credentials, calls whose combined
   * metadata contains more than one `authorization` header fail with
   * `UNAUTHENTICATED` instead of sending ambiguous credentials.
   */
  def withCallCredentials(options: CallOptions, credentials: CallCredentials): CallOptions = {
    val combined = Option(options.getCredentials).fold(credentials)(rejectMultipleAuthorizations(_, credentials))
    options.withCallCredentials(combined)
  }

  private def rejectMultipleAuthorizations(first: CallCredentials, second: CallCredentials): CallCredentials = {
    val composite = new CompositeCallCredentials(first, second)
    new CallCredentials {
      override def applyRequestMetadata(
        requestInfo: CallCredentials.RequestInfo,
        appExecutor: Executor,
        applier: CallCredentials.MetadataApplier,
      ): Unit = {
        val checkingApplier = new CallCredentials.MetadataApplier {
          override def apply(headers: Metadata): Unit = {
            if (hasMultipleAuthorizations(headers)) {
              applier.fail(
                Status.UNAUTHENTICATED.withDescription("Combined call credentials produced more than one authorization header"),
              )
            } else {
              applier.apply(headers)
            }
          }

          override def fail(status: Status): Unit = applier.fail(status)
        }
        composite.applyRequestMetadata(requestInfo, appExecutor, checkingApplier)
      }
    }
  }

  private def hasMultipleAuthorizations(headers: Metadata): Boolean = {
    val values = headers.getAll(AuthorizationKey)
    if (values == null) {
      false
    } else {
      val iterator = values.iterator()
      iterator.hasNext && {
        val _ = iterator.next()
        iterator.hasNext
      }
    }
  }

  private[auth] def parseServiceUri(authority: String, serviceName: String): Either[Status, URI] = {
    // https://github.com/grpc/grpc-java/blob/v1.85.1/auth/src/main/java/io/grpc/auth/GoogleAuthLibraryCallCredentials.java#L165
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
}

/**
 * Adapts a `com.google.auth.Credentials` instance to gRPC
 * [[io.grpc.CallCredentials]].
 *
 * Calls using `OAuth2Credentials` (including `GoogleCredentials` and its
 * subclasses), `ServiceAccountJwtAccessCredentials`, `JwtCredentials`, or
 * `ApiKeyCredentials` require a channel with
 * [[io.grpc.SecurityLevel.PRIVACY_AND_INTEGRITY]] (TLS) and fail with
 * `UNAUTHENTICATED` otherwise. This is stricter than `grpc-java`'s
 * `GoogleAuthLibraryCallCredentials`, which only enforces
 * `PRIVACY_AND_INTEGRITY` for `GoogleCredentials`.
 *
 * Custom `com.google.auth.Credentials` subclasses outside those types are
 * allowed on channels with lower security levels (for example, local plaintext
 * channels in tests or emulators); callers supplying custom secret-bearing
 * credentials are responsible for using an encrypted channel.
 */
final class Credentials(credentials: GoogleAuthCredentials) {

  // Bearer-token, JWT and API key credentials must only be sent over encrypted channels
  private val requirePrivacy = credentials match {
    case _: OAuth2Credentials | _: ServiceAccountJwtAccessCredentials | _: JwtCredentials | _: ApiKeyCredentials => true
    case _ => false
  }

  private val serviceUris = new ConcurrentHashMap[String, ConcurrentHashMap[String, URI]]()
  private val headersLock = new AnyRef
  @volatile private var lastHeaders: Credentials.CachedHeaders | Null = null

  // https://github.com/grpc/grpc-java/blob/v1.85.1/auth/src/main/java/io/grpc/auth/GoogleAuthLibraryCallCredentials.java#L98
  val callCredentials: CallCredentials = new CallCredentials {
    override def applyRequestMetadata(
      requestInfo: CallCredentials.RequestInfo,
      appExecutor: Executor,
      applier: CallCredentials.MetadataApplier,
    ) = {
      val security = requestInfo.getSecurityLevel
      if (requirePrivacy && security != SecurityLevel.PRIVACY_AND_INTEGRITY) {
        val desc = s"Credentials require channel with PRIVACY_AND_INTEGRITY security level. Observed security level: $security"
        applier.fail(Status.UNAUTHENTICATED.withDescription(desc))
      } else {
        val authority = requestInfo.getAuthority
        val serviceName = requestInfo.getMethodDescriptor.getServiceName
        if (authority == null) {
          applier.fail(Status.UNAUTHENTICATED.withDescription("Missing authority for auth"))
        } else if (serviceName == null) {
          applier.fail(Status.UNAUTHENTICATED.withDescription("Missing service name for auth"))
        } else {
          serviceUri(authority, serviceName) match {
            case Left(status) => applier.fail(status)
            case Right(uri) => applyCredentials(uri, appExecutor, applier)
          }
        }
      }
    }
  }

  private def applyCredentials(
    uri: URI,
    appExecutor: Executor,
    applier: CallCredentials.MetadataApplier,
  ): Unit = {
    val completed = new AtomicBoolean(false)
    val callback = new RequestMetadataCallback {
      override def onSuccess(metadata: java.util.Map[String, java.util.List[String]]): Unit = {
        val result =
          try Right(cachedHeaders(metadata))
          catch {
            case NonFatal(t) => Left(mapError(t))
          }
        if (completed.compareAndSet(false, true)) {
          result match {
            case Right(headers) => applier.apply(headers)
            case Left(status) => applier.fail(status)
          }
        }
      }

      override def onFailure(exception: Throwable): Unit = {
        if (completed.compareAndSet(false, true)) {
          applier.fail(mapError(exception))
        }
      }
    }
    try {
      credentials.getRequestMetadata(uri, appExecutor, callback)
    } catch {
      case NonFatal(t) =>
        if (completed.compareAndSet(false, true)) {
          applier.fail(mapError(t))
        } else {
          throw t
        }
    }
  }

  private def serviceUri(authority: String, serviceName: String): Either[Status, URI] = {
    val existingByService = serviceUris.get(authority)
    val cached = if (existingByService != null) existingByService.get(serviceName) else null
    if (cached != null) {
      Right(cached)
    } else {
      Credentials.parseServiceUri(authority, serviceName).map { uri =>
        val byService =
          if (existingByService != null) existingByService
          else {
            val created = new ConcurrentHashMap[String, URI]()
            val raced = serviceUris.putIfAbsent(authority, created)
            if (raced != null) raced else created
          }
        val _ = byService.putIfAbsent(serviceName, uri)
        uri
      }
    }
  }

  // Re-use the converted Metadata when GoogleAuthCredentials returns the same
  // cached map instance, avoiding per-RPC header parsing and allocation. This
  // assumes the credential returns an immutable map that is replaced on refresh
  // (as OAuth2Credentials does), rather than mutating the same map in place.
  private def cachedHeaders(metadata: java.util.Map[String, java.util.List[String]]): Metadata = {
    val current = lastHeaders
    if (current != null && (current.metadata eq metadata)) {
      current.headers
    } else {
      headersLock.synchronized {
        val updated = lastHeaders
        if (updated != null && (updated.metadata eq metadata)) {
          updated.headers
        } else {
          val headers = toHeaders(metadata)
          lastHeaders = new Credentials.CachedHeaders(metadata, headers)
          headers
        }
      }
    }
  }

  // https://github.com/grpc/grpc-java/blob/v1.85.1/auth/src/main/java/io/grpc/auth/GoogleAuthLibraryCallCredentials.java#L148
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

  // https://github.com/grpc/grpc-java/blob/v1.85.1/auth/src/main/java/io/grpc/auth/GoogleAuthLibraryCallCredentials.java#L195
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
