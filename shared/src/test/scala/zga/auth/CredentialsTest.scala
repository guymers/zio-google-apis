package zga.auth

import com.google.auth.Credentials as GoogleAuthCredentials
import com.google.auth.RequestMetadataCallback
import com.google.auth.Retryable
import io.grpc.Metadata
import io.grpc.Status
import zio.ZIO
import zio.durationInt
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

object CredentialsTest extends ZIOSpecDefault {

  private val uri = URI.create("https://test.googleapis.com/test.Service")

  private val authorizationKey = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

  private val traceKey = Metadata.Key.of("trace-bin", Metadata.BINARY_BYTE_MARSHALLER)

  override val spec = suite("Credentials")(
    test("converts request metadata into headers") {
      for {
        _ <- ZIO.unit
        credentials = new Credentials(googleCredentials { _ =>
          Map(
            "authorization" -> List("Bearer token"),
            "trace-bin" -> List("aGVsbG8="),
          )
        })
        headers <- credentials.headers(uri)
      } yield {
        assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer token")) &&
        assertTrue(Option(headers.get(traceKey)).map(new String(_, StandardCharsets.UTF_8)) == Some("hello"))
      }
    },
    test("passes the service URI to the credentials") {
      for {
        _ <- ZIO.unit
        seen = new AtomicReference[URI]()
        credentials = new Credentials(googleCredentials { uri =>
          seen.set(uri)
          Map("authorization" -> List("Bearer token"))
        })
        _ <- credentials.headers(uri)
      } yield {
        assertTrue(seen.get == uri)
      }
    },
    test("maps a retryable exception to UNAVAILABLE") {
      for {
        _ <- ZIO.unit
        credentials = new Credentials(googleCredentials(_ => throw new RetryableException))
        result <- credentials.headers(uri).either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAVAILABLE))
      }
    },
    test("maps any other exception to UNAUTHENTICATED") {
      for {
        _ <- ZIO.unit
        credentials = new Credentials(googleCredentials(_ => throw new RuntimeException))
        result <- credentials.headers(uri).either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
      }
    },
    test("maps a header that cannot be represented to UNAUTHENTICATED") {
      for {
        _ <- ZIO.unit
        credentials = new Credentials(googleCredentials(_ => Map("bad key" -> List("value"))))
        result <- credentials.headers(uri).either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
      }
    },
    test("uses the async callback API without hopping threads on a cache hit") {
      val callbackThread = new AtomicReference[Thread]()
      val raw = Map("authorization" -> List("Bearer cached").asJava).asJava
      val creds = new GoogleAuthCredentials {
        override def getAuthenticationType = "test"
        override def getRequestMetadata(uri: URI) = throw new AssertionError("blocking path should not be used")
        override def getRequestMetadata(uri: URI, executor: Executor, callback: RequestMetadataCallback): Unit = {
          callbackThread.set(Thread.currentThread())
          callback.onSuccess(raw)
        }
        override def hasRequestMetadata = true
        override def hasRequestMetadataOnly = true
        override def refresh() = ()
      }
      val credentials = new Credentials(creds)
      for {
        headers <- credentials.headers(uri)
      } yield {
        assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer cached")) &&
        assertTrue(!callbackThread.get().getName.contains("blocking"))
      }
    },
    test("caches converted metadata by raw map identity without sharing mutations") {
      val firstRaw = Map("authorization" -> List("Bearer token-1").asJava).asJava
      val secondRaw = Map("authorization" -> List("Bearer token-2").asJava).asJava
      val currentRaw = new AtomicReference[java.util.Map[String, java.util.List[String]]](firstRaw)
      val credentials = new Credentials(new GoogleAuthCredentials {
        override def getAuthenticationType = "test"
        override def getRequestMetadata(uri: URI) = currentRaw.get()
        override def hasRequestMetadata = true
        override def hasRequestMetadataOnly = true
        override def refresh() = ()
      })
      val extraKey = Metadata.Key.of("x-extra", Metadata.ASCII_STRING_MARSHALLER)
      for {
        h1 <- credentials.headers(uri)
        _ = h1.put(extraKey, "mutated")
        h2 <- credentials.headers(uri)
        _ = currentRaw.set(secondRaw)
        h3 <- credentials.headers(uri)
      } yield {
        assertTrue(Option(h1.get(authorizationKey)) == Some("Bearer token-1")) &&
        assertTrue(Option(h2.get(authorizationKey)) == Some("Bearer token-1")) &&
        assertTrue(Option(h2.get(extraKey)).isEmpty) &&
        assertTrue(Option(h3.get(authorizationKey)) == Some("Bearer token-2"))
      }
    },
    suite("service URI")(
      test("uses https and omits the default port") {
        for {
          serviceUri <- Credentials.serviceUri("run.googleapis.com:443", "google.cloud.run.v2.Jobs")
        } yield {
          assertTrue(serviceUri.toString == "https://run.googleapis.com/google.cloud.run.v2.Jobs")
        }
      },
      test("keeps a non-default port") {
        for {
          serviceUri <- Credentials.serviceUri("localhost:8080", "test.Service")
        } yield {
          assertTrue(serviceUri.toString == "https://localhost:8080/test.Service")
        }
      },
      test("parseServiceUri fails with UNAUTHENTICATED for an invalid authority") {
        assertTrue(statusCode(Credentials.parseServiceUri("[::1", "test.Service")) == Some(Status.Code.UNAUTHENTICATED))
      },
    ),
  ) @@ TestAspect.timeout(15.seconds)

  private def googleCredentials(f: URI => Map[String, List[String]]) = new GoogleAuthCredentials {
    override def getAuthenticationType = "test"
    override def getRequestMetadata(uri: URI) = f(uri).map { case (key, values) => key -> values.asJava }.asJava
    override def hasRequestMetadata = true
    override def hasRequestMetadataOnly = true
    override def refresh() = ()
  }

  private def statusCode[A](result: Either[Status, A]) = result.swap.toOption.map(_.getCode)

  private class RetryableException extends RuntimeException with Retryable {
    override def isRetryable = true
    override def getRetryCount = 1
  }
}
