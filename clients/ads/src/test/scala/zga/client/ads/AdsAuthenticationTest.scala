package zga.client.ads

import com.google.auth.Credentials as GoogleAuthCredentials
import io.grpc.Attributes
import io.grpc.CallCredentials
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.SecurityLevel
import io.grpc.Status
import zga.client.ads.auth.AdsAuthentication
import zga.client.ads.auth.LinkedCustomerId
import zga.client.ads.auth.LoginCustomerId
import zio.ZIO
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import scala.jdk.CollectionConverters.*

object AdsAuthenticationTest extends ZIOSpecDefault {

  override val spec = suite("AdsAuthentication")(
    test("customer id and credentials in call credentials metadata") {
      val login = LoginCustomerId(1234567890L)
      val linked = LinkedCustomerId(2345678901L)
      val auth = AdsAuthentication.fromGoogle(credentials, loginCustomerId = None, linkedCustomerId = None)
        .withLoginCustomerId(login)
        .withLinkedCustomerId(linked)
      for {
        metadata <- applyCredentials(auth.callCredentials)
      } yield assertTrue(
        toMap(metadata) == Map(
          "authorization" -> List("Bearer token"),
          "login-customer-id" -> List(login.value.toString),
          "linked-customer-id" -> List(linked.value.toString),
        ),
      )
    },
    test("omits customer id headers when none are set") {
      val auth = AdsAuthentication.fromGoogle(credentials, loginCustomerId = None, linkedCustomerId = None)
      for {
        metadata <- applyCredentials(auth.callCredentials)
      } yield assertTrue(
        toMap(metadata) == Map(
          "authorization" -> List("Bearer token"),
        ),
      )
    },
  )

  private def toMap(metadata: Metadata): Map[String, List[String]] = {
    metadata.keys.asScala.map { key =>
      val k = Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER)
      key -> metadata.getAll(k).asScala.toList
    }.toMap
  }

  private def applyCredentials(callCredentials: CallCredentials) = ZIO.async[Any, Status, Metadata] { cb =>
    val info = new CallCredentials.RequestInfo {
      override def getMethodDescriptor = methodDescriptor
      override def getSecurityLevel = SecurityLevel.PRIVACY_AND_INTEGRITY
      override def getAuthority = AdsChannel.Host
      override def getTransportAttrs = Attributes.EMPTY
    }
    val applier = new CallCredentials.MetadataApplier {
      override def apply(headers: Metadata) = cb(ZIO.succeed(headers))
      override def fail(status: Status) = cb(ZIO.fail(status))
    }
    callCredentials.applyRequestMetadata(info, _.run(), applier)
  }

  private lazy val marshaller = new MethodDescriptor.Marshaller[Unit] {
    override def stream(value: Unit) = new ByteArrayInputStream(Array.emptyByteArray)
    override def parse(stream: InputStream) = ()
  }

  private lazy val methodDescriptor = MethodDescriptor
    .newBuilder[Unit, Unit]()
    .setType(MethodDescriptor.MethodType.UNARY)
    .setFullMethodName("test.Service/Method")
    .setRequestMarshaller(marshaller)
    .setResponseMarshaller(marshaller)
    .build()

  private lazy val credentials = new GoogleAuthCredentials {
    override def getAuthenticationType = "test"
    override def getRequestMetadata(uri: URI) = Map("authorization" -> List("Bearer token").asJava).asJava
    override def hasRequestMetadata = true
    override def hasRequestMetadataOnly = true
    override def refresh() = ()
  }
}
