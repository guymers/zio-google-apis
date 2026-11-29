package zga.client.ads.auth

import com.google.auth.Credentials as GoogleAuthCredentials
import io.grpc.Metadata
import io.grpc.Status
import zga.auth.Credentials
import zga.client.SafeMetadata
import zio.Trace
import zio.ZIO

import java.net.URI

object AdsAuthentication {

  // https://github.com/googleads/google-ads-java/blob/48.0.0/google-ads/src/main/java/com/google/ads/googleads/lib/GoogleAdsClient.java#L170
  val scopes = List(
    "https://www.googleapis.com/auth/adwords",
  )

  def apply(
    credentials: Credentials,
    loginCustomerId: Option[LoginCustomerId],
    linkedCustomerId: Option[LinkedCustomerId],
  ): AdsAuthentication = {
    new AdsAuthentication(credentials, Headers(loginCustomerId, linkedCustomerId))
  }

  def fromGoogle(
    credentials: GoogleAuthCredentials,
    loginCustomerId: Option[LoginCustomerId],
    linkedCustomerId: Option[LinkedCustomerId],
  ) = apply(Credentials.create(credentials, scopes), loginCustomerId, linkedCustomerId)

  case class Headers(
    loginCustomerId: Option[LoginCustomerId],
    linkedCustomerId: Option[LinkedCustomerId],
  ) {
    def metadata = {
      val m = new Metadata
      putInto(m)
      m
    }

    private[auth] def putInto(metadata: Metadata): Unit = {
      loginCustomerId.foreach(id => metadata.put(Headers.LoginCustomerId, id.value))
      linkedCustomerId.foreach(id => metadata.put(Headers.LinkedCustomerId, id.value))
    }
  }

  object Headers {
    private val stringAsciiMarshaller = Metadata.ASCII_STRING_MARSHALLER
    private val longAsciiMarshaller = new Metadata.AsciiMarshaller[Long] {
      override def toAsciiString(value: Long) = stringAsciiMarshaller.toAsciiString(value.toString)
      override def parseAsciiString(serialized: String) = stringAsciiMarshaller.parseAsciiString(serialized).toLong
    }

    // https://github.com/googleads/google-ads-java/blob/48.0.0/google-ads/src/main/java/com/google/ads/googleads/lib/GoogleAdsHeaderProvider.java#L66
    val LoginCustomerId = Metadata.Key.of("login-customer-id", longAsciiMarshaller)
    val LinkedCustomerId = Metadata.Key.of("linked-customer-id", longAsciiMarshaller)
  }
}

final class AdsAuthentication(credentials: Credentials, headers: AdsAuthentication.Headers) {

  def metadata(uri: URI)(using Trace): ZIO[Any, Status, SafeMetadata] = for {
    metadata <- credentials.headers(uri)
    _ = headers.putInto(metadata)
    safe <- SafeMetadata.fromMetadata(metadata)
  } yield safe

  def metadata(authority: String, serviceName: String)(using Trace): ZIO[Any, Status, SafeMetadata] = {
    Credentials.serviceUri(authority, serviceName).flatMap(metadata)
  }

  def withLoginCustomerId(loginCustomerId: LoginCustomerId) = {
    new AdsAuthentication(credentials, headers.copy(loginCustomerId = Some(loginCustomerId)))
  }

  def withLinkedCustomerId(linkedCustomerId: LinkedCustomerId) = {
    new AdsAuthentication(credentials, headers.copy(linkedCustomerId = Some(linkedCustomerId)))
  }
}
