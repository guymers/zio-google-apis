package zga.client.ads.auth

import com.google.auth.Credentials as GoogleAuthCredentials
import io.grpc.CallCredentials
import io.grpc.CompositeCallCredentials
import io.grpc.Metadata
import zga.auth.Credentials

import java.util.concurrent.Executor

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
    private[auth] def metadata = {
      val m = new Metadata
      loginCustomerId.foreach(id => m.put(Headers.LoginCustomerId, id.value))
      linkedCustomerId.foreach(id => m.put(Headers.LinkedCustomerId, id.value))
      m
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

  private[client] val callCredentials: CallCredentials = {
    val extra = headers.metadata
    if (extra.keys.isEmpty) {
      credentials.callCredentials
    } else {
      new CompositeCallCredentials(credentials.callCredentials, staticHeaders(extra))
    }
  }

  private def staticHeaders(extra: Metadata): CallCredentials = {
    (_: CallCredentials.RequestInfo, _: Executor, applier: CallCredentials.MetadataApplier) => applier.apply(extra)
  }

  def withLoginCustomerId(loginCustomerId: LoginCustomerId) = {
    new AdsAuthentication(credentials, headers.copy(loginCustomerId = Some(loginCustomerId)))
  }

  def withLinkedCustomerId(linkedCustomerId: LinkedCustomerId) = {
    new AdsAuthentication(credentials, headers.copy(linkedCustomerId = Some(linkedCustomerId)))
  }
}
