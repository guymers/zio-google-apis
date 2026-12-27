package zga.auth

import com.google.auth.ApiKeyCredentials
import com.google.auth.Credentials as GoogleAuthCredentials
import com.google.auth.RequestMetadataCallback
import com.google.auth.Retryable
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.google.auth.oauth2.JwtClaims
import com.google.auth.oauth2.JwtCredentials
import com.google.auth.oauth2.OAuth2Credentials
import com.google.auth.oauth2.ServiceAccountJwtAccessCredentials
import io.grpc.Attributes
import io.grpc.CallCredentials
import io.grpc.CallOptions
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.SecurityLevel
import io.grpc.Status
import zio.ZIO
import zio.durationInt
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

object CredentialsTest extends ZIOSpecDefault {

  private val authorizationKey = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

  private val traceKey = Metadata.Key.of("trace-bin", Metadata.BINARY_BYTE_MARSHALLER)

  private val extraKey = Metadata.Key.of("x-extra", Metadata.ASCII_STRING_MARSHALLER)

  override val spec = suite("Credentials")(
    test("converts request metadata into headers") {
      val credentials = new Credentials(googleCredentials { _ =>
        Map(
          "authorization" -> List("Bearer token"),
          "trace-bin" -> List("aGVsbG8="),
        )
      })
      for {
        headers <- applyCredentials(credentials.callCredentials)
      } yield {
        assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer token")) &&
        assertTrue(Option(headers.get(traceKey)).map(new String(_, StandardCharsets.UTF_8)) == Some("hello"))
      }
    },
    test("passes the service URI derived from authority and method to the credentials") {
      val seen = new AtomicReference[URI]()
      val credentials = new Credentials(googleCredentials { uri =>
        seen.set(uri)
        Map("authorization" -> List("Bearer token"))
      })
      for {
        _ <- applyCredentials(credentials.callCredentials, authority = "run.googleapis.com:443", fullMethodName = "google.cloud.run.v2.Jobs/GetJob")
      } yield {
        assertTrue(seen.get == URI.create("https://run.googleapis.com/google.cloud.run.v2.Jobs"))
      }
    },
    test("reuses converted metadata when credentials return the same cached map") {
      val raw1 = Map("authorization" -> List("Bearer token-1").asJava).asJava
      val raw2 = Map("authorization" -> List("Bearer token-2").asJava).asJava
      val current = new AtomicReference(raw1)
      val creds = new GoogleAuthCredentials {
        override def getAuthenticationType = "test"
        override def getRequestMetadata(uri: URI) = current.get()
        override def hasRequestMetadata = true
        override def hasRequestMetadataOnly = true
        override def refresh() = ()
      }
      val credentials = new Credentials(creds)
      for {
        first <- applyCredentials(credentials.callCredentials)
        second <- applyCredentials(credentials.callCredentials)
        _ <- ZIO.succeed(current.set(raw2))
        third <- applyCredentials(credentials.callCredentials)
      } yield {
        assertTrue(first eq second) &&
        assertTrue(Option(first.get(authorizationKey)) == Some("Bearer token-1")) &&
        assertTrue(third ne first) &&
        assertTrue(Option(third.get(authorizationKey)) == Some("Bearer token-2"))
      }
    },
    test("reuses empty metadata when credentials return null") {
      val creds = new GoogleAuthCredentials {
        override def getAuthenticationType = "test"
        override def getRequestMetadata(uri: URI) = null
        override def hasRequestMetadata = true
        override def hasRequestMetadataOnly = true
        override def refresh() = ()
      }
      val credentials = new Credentials(creds)
      for {
        first <- applyCredentials(credentials.callCredentials)
        second <- applyCredentials(credentials.callCredentials)
      } yield {
        assertTrue(first eq second) &&
        assertTrue(first.keys.isEmpty)
      }
    },
    test("maps a retryable exception to UNAVAILABLE") {
      val credentials = new Credentials(googleCredentials(_ => throw new RetryableException))
      for {
        result <- applyCredentials(credentials.callCredentials).either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAVAILABLE))
      }
    },
    test("maps any other exception to UNAUTHENTICATED") {
      val credentials = new Credentials(googleCredentials(_ => throw new RuntimeException))
      for {
        result <- applyCredentials(credentials.callCredentials).either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
      }
    },
    test("maps a header that cannot be represented to UNAUTHENTICATED") {
      val credentials = new Credentials(googleCredentials(_ => Map("bad key" -> List("value"))))
      for {
        result <- applyCredentials(credentials.callCredentials).either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
      }
    },
    test("uses the async callback API without hopping threads when the callback completes inline") {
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
        // reset the fiber's op counter so the scheduler does not yield before applying credentials
        _ <- ZIO.yieldNow
        callerThread <- ZIO.succeed(Thread.currentThread())
        headers <- applyCredentials(credentials.callCredentials)
      } yield {
        assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer cached")) &&
        assertTrue(callbackThread.get() eq callerThread)
      }
    },
    test("maps a synchronous exception from the async API to UNAUTHENTICATED") {
      val creds = new GoogleAuthCredentials {
        override def getAuthenticationType = "test"
        override def getRequestMetadata(uri: URI) = throw new AssertionError("blocking path should not be used")
        override def getRequestMetadata(uri: URI, executor: Executor, callback: RequestMetadataCallback): Unit = {
          throw new RuntimeException("boom")
        }
        override def hasRequestMetadata = true
        override def hasRequestMetadataOnly = true
        override def refresh() = ()
      }
      val credentials = new Credentials(creds)
      for {
        result <- applyCredentials(credentials.callCredentials).either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
      }
    },
    test("does not fail the applier twice when an inline callback throws after applying") {
      val boom = new RuntimeException("after apply")
      val raw = Map("authorization" -> List("Bearer cached").asJava).asJava
      val creds = new GoogleAuthCredentials {
        override def getAuthenticationType = "test"
        override def getRequestMetadata(uri: URI) = throw new AssertionError("blocking path should not be used")
        override def getRequestMetadata(uri: URI, executor: Executor, callback: RequestMetadataCallback): Unit = {
          callback.onSuccess(raw)
        }
        override def hasRequestMetadata = true
        override def hasRequestMetadataOnly = true
        override def refresh() = ()
      }
      val credentials = new Credentials(creds)
      val applyCount = new AtomicInteger(0)
      val failCount = new AtomicInteger(0)
      val info = requestInfo()
      val applier = new CallCredentials.MetadataApplier {
        override def apply(headers: Metadata) = {
          val _ = applyCount.incrementAndGet()
          throw boom
        }
        override def fail(status: Status) = {
          val _ = failCount.incrementAndGet()
        }
      }
      val caught =
        try {
          credentials.callCredentials.applyRequestMetadata(info, _.run(), applier)
          None
        } catch {
          case t: RuntimeException => Some(t)
        }
      assertTrue(caught.contains(boom)) &&
      assertTrue(applyCount.get() == 1) &&
      assertTrue(failCount.get() == 0)
    },
    suite("requires PRIVACY_AND_INTEGRITY") {
      val token = AccessToken.newBuilder().setTokenValue("secret-token").build()

      def assertRequiresPrivacy(
        rawCreds: GoogleAuthCredentials,
        checkSecure: Metadata => Boolean = h => Option(h.get(authorizationKey)).exists(_.startsWith("Bearer ")),
      ) = {
        val credentials = new Credentials(rawCreds)
        for {
          insecure <- applyCredentials(credentials.callCredentials, securityLevel = SecurityLevel.NONE).either
          integrityOnly <- applyCredentials(credentials.callCredentials, securityLevel = SecurityLevel.INTEGRITY).either
          secure <- applyCredentials(credentials.callCredentials, securityLevel = SecurityLevel.PRIVACY_AND_INTEGRITY)
        } yield {
          assertTrue(statusCode(insecure) == Some(Status.Code.UNAUTHENTICATED)) &&
          assertTrue(statusCode(integrityOnly) == Some(Status.Code.UNAUTHENTICATED)) &&
          assertTrue(checkSecure(secure))
        }
      }

      test("for GoogleCredentials") {
        assertRequiresPrivacy(GoogleCredentials.create(token))
      } ::
      test("for OAuth2Credentials") {
        assertRequiresPrivacy(OAuth2Credentials.create(token))
      } ::
      test("for JWT credentials") {
        val jwtClaims = JwtClaims.newBuilder()
          .setIssuer("test@example.iam.gserviceaccount.com")
          .setSubject("test@example.iam.gserviceaccount.com")
          .setAudience("https://test.googleapis.com/test.Service")
          .build()
        val serviceAccountJwt = ServiceAccountJwtAccessCredentials.newBuilder()
          .setClientEmail("test@example.iam.gserviceaccount.com")
          .setPrivateKey(rsaPrivateKey)
          .build()
        val jwt = JwtCredentials.newBuilder()
          .setPrivateKey(rsaPrivateKey)
          .setJwtClaims(jwtClaims)
          .build()
        for {
          serviceAccountResult <- assertRequiresPrivacy(serviceAccountJwt)
          jwtResult <- assertRequiresPrivacy(jwt)
        } yield {
          serviceAccountResult && jwtResult
        }
      } ::
      test("for ApiKeyCredentials") {
        val apiKeyHeader = Metadata.Key.of("x-goog-api-key", Metadata.ASCII_STRING_MARSHALLER)
        assertRequiresPrivacy(
          ApiKeyCredentials.create("secret-api-key"),
          secure => Option(secure.get(apiKeyHeader)) == Some("secret-api-key"),
        )
      } :: Nil
    },
    test("fails with UNAUTHENTICATED when authority is missing") {
      val credentials = new Credentials(googleCredentials(_ => Map("authorization" -> List("Bearer token"))))
      for {
        result <- applyCredentials(credentials.callCredentials, authority = null).either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
      }
    },
    test("fails with UNAUTHENTICATED when service name is missing") {
      val credentials = new Credentials(googleCredentials(_ => Map("authorization" -> List("Bearer token"))))
      for {
        result <- applyCredentials(credentials.callCredentials, fullMethodName = "Method").either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
      }
    },
    test("fails with UNAUTHENTICATED for an invalid authority") {
      val credentials = new Credentials(googleCredentials(_ => Map("authorization" -> List("Bearer token"))))
      for {
        result <- applyCredentials(credentials.callCredentials, authority = "[::1").either
      } yield {
        assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
      }
    },
    suite("create")(
      test("applies scopes when GoogleCredentials requires scoping") {
        val scopedToken = AccessToken.newBuilder().setTokenValue("scoped-token").build()
        val seenScopes = new AtomicReference[List[String]]()
        val raw = new GoogleCredentials(GoogleCredentials.newBuilder()) {
          override def createScopedRequired() = true
          override def createScoped(scopes: java.util.Collection[String]) = {
            seenScopes.set(scopes.asScala.toList)
            GoogleCredentials.create(scopedToken)
          }
        }
        val credentials = Credentials.create(raw, List("scope-a", "scope-b"))
        for {
          headers <- applyCredentials(credentials.callCredentials)
        } yield {
          assertTrue(seenScopes.get() == List("scope-a", "scope-b")) &&
          assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer scoped-token"))
        }
      },
      test("ignores scopes when GoogleCredentials does not require scoping") {
        val originalToken = AccessToken.newBuilder().setTokenValue("original-token").build()
        val raw = new GoogleCredentials(GoogleCredentials.newBuilder().setAccessToken(originalToken)) {
          override def createScopedRequired() = false
          override def createScoped(scopes: java.util.Collection[String]) = {
            throw new AssertionError("createScoped should not be called")
          }
        }
        val credentials = Credentials.create(raw, List("scope-a"))
        for {
          headers <- applyCredentials(credentials.callCredentials)
        } yield {
          assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer original-token"))
        }
      },
      test("ignores scopes for non-GoogleCredentials") {
        val raw = googleCredentials(_ => Map("authorization" -> List("Bearer custom-token")))
        val credentials = Credentials.create(raw, List("scope-a"))
        for {
          headers <- applyCredentials(credentials.callCredentials)
        } yield {
          assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer custom-token"))
        }
      },
    ),
    suite("withCallCredentials")(
      test("composes with credentials already on CallOptions") {
        val first = new Metadata
        first.put(extraKey, "first")
        val second = new Metadata
        second.put(authorizationKey, "Bearer second")
        val options = Credentials.withCallCredentials(
          CallOptions.DEFAULT.withCallCredentials(staticCallCredentials(first)),
          staticCallCredentials(second),
        )
        for {
          headers <- applyCredentials(options.getCredentials)
        } yield {
          assertTrue(Option(headers.get(extraKey)) == Some("first")) &&
          assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer second"))
        }
      },
      test("allows a single authorization header from existing credentials on CallOptions") {
        val first = new Metadata
        first.put(authorizationKey, "Bearer first")
        val second = new Metadata
        second.put(extraKey, "second")
        val options = Credentials.withCallCredentials(
          CallOptions.DEFAULT.withCallCredentials(staticCallCredentials(first)),
          staticCallCredentials(second),
        )
        for {
          headers <- applyCredentials(options.getCredentials)
        } yield {
          assertTrue(Option(headers.get(authorizationKey)) == Some("Bearer first")) &&
          assertTrue(Option(headers.get(extraKey)) == Some("second"))
        }
      },
      test("allows non-authorization headers with multiple values") {
        val first = new Metadata
        first.put(extraKey, "first")
        val second = new Metadata
        second.put(extraKey, "second")
        val options = Credentials.withCallCredentials(
          CallOptions.DEFAULT.withCallCredentials(staticCallCredentials(first)),
          staticCallCredentials(second),
        )
        for {
          headers <- applyCredentials(options.getCredentials)
        } yield {
          assertTrue(Option(headers.getAll(extraKey)).map(_.asScala.toList) == Some(List("first", "second")))
        }
      },
      test("fails with UNAUTHENTICATED when both credentials produce an authorization header") {
        val mixedCaseAuthKey = Metadata.Key.of("Authorization", Metadata.ASCII_STRING_MARSHALLER)
        val first = new Metadata
        first.put(mixedCaseAuthKey, "Bearer service")
        val second = new Metadata
        second.put(authorizationKey, "Bearer user")
        val options = Credentials.withCallCredentials(
          CallOptions.DEFAULT.withCallCredentials(staticCallCredentials(first)),
          staticCallCredentials(second),
        )
        for {
          result <- applyCredentials(options.getCredentials).either
        } yield {
          assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
        }
      },
      test("fails with UNAUTHENTICATED when one composed credential produces multiple authorization headers") {
        val first = new Metadata
        first.put(authorizationKey, "Bearer first")
        first.put(authorizationKey, "Bearer second")
        val second = new Metadata
        second.put(extraKey, "extra")
        val options = Credentials.withCallCredentials(
          CallOptions.DEFAULT.withCallCredentials(staticCallCredentials(first)),
          staticCallCredentials(second),
        )
        for {
          result <- applyCredentials(options.getCredentials).either
        } yield {
          assertTrue(statusCode(result) == Some(Status.Code.UNAUTHENTICATED))
        }
      },
      test("propagates failures from existing or added credentials") {
        val ok = new Metadata
        ok.put(extraKey, "ok")
        val failing: CallCredentials = {
          (_: CallCredentials.RequestInfo, _: Executor, applier: CallCredentials.MetadataApplier) =>
            applier.fail(Status.UNAVAILABLE.withDescription("boom"))
        }
        val firstFails = Credentials.withCallCredentials(
          CallOptions.DEFAULT.withCallCredentials(failing),
          staticCallCredentials(ok),
        )
        val secondFails = Credentials.withCallCredentials(
          CallOptions.DEFAULT.withCallCredentials(staticCallCredentials(ok)),
          failing,
        )
        for {
          firstResult <- applyCredentials(firstFails.getCredentials).either
          secondResult <- applyCredentials(secondFails.getCredentials).either
        } yield {
          assertTrue(statusCode(firstResult) == Some(Status.Code.UNAVAILABLE)) &&
          assertTrue(statusCode(secondResult) == Some(Status.Code.UNAVAILABLE))
        }
      },
    ),
    suite("service URI")(
      test("uses https and omits the default port") {
        assertTrue(
          Credentials.parseServiceUri("run.googleapis.com:443", "google.cloud.run.v2.Jobs") ==
            Right(URI.create("https://run.googleapis.com/google.cloud.run.v2.Jobs")),
        )
      },
      test("keeps a non-default port") {
        assertTrue(
          Credentials.parseServiceUri("localhost:8080", "test.Service") ==
            Right(URI.create("https://localhost:8080/test.Service")),
        )
      },
      test("parseServiceUri fails with UNAUTHENTICATED for an invalid authority") {
        assertTrue(statusCode(Credentials.parseServiceUri("[::1", "test.Service")) == Some(Status.Code.UNAUTHENTICATED))
      },
    ),
  ) @@ TestAspect.timeout(15.seconds)

  private def staticCallCredentials(headers: Metadata): CallCredentials = {
    (_: CallCredentials.RequestInfo, _: Executor, applier: CallCredentials.MetadataApplier) => applier.apply(headers)
  }

  private def requestInfo(
    authority: String = "test.googleapis.com",
    fullMethodName: String = "test.Service/Method",
    securityLevel: SecurityLevel = SecurityLevel.PRIVACY_AND_INTEGRITY,
  ) = new CallCredentials.RequestInfo {
    override def getMethodDescriptor = methodDescriptor(fullMethodName)
    override def getSecurityLevel = securityLevel
    override def getAuthority = authority
    override def getTransportAttrs = Attributes.EMPTY
  }

  private def applyCredentials(
    callCredentials: CallCredentials,
    authority: String = "test.googleapis.com",
    fullMethodName: String = "test.Service/Method",
    securityLevel: SecurityLevel = SecurityLevel.PRIVACY_AND_INTEGRITY,
  ) = ZIO.async[Any, Status, Metadata] { cb =>
    val info = requestInfo(authority = authority, fullMethodName = fullMethodName, securityLevel = securityLevel)
    val applier = new CallCredentials.MetadataApplier {
      override def apply(headers: Metadata) = cb(ZIO.succeed(headers))
      override def fail(status: Status) = cb(ZIO.fail(status))
    }
    callCredentials.applyRequestMetadata(info, _.run(), applier)
  }

  private lazy val rsaPrivateKey = {
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    generator.generateKeyPair().getPrivate
  }

  private lazy val marshaller = new MethodDescriptor.Marshaller[Unit] {
    override def stream(value: Unit) = new ByteArrayInputStream(Array.emptyByteArray)
    override def parse(stream: InputStream) = ()
  }

  private def methodDescriptor(fullMethodName: String) = MethodDescriptor
    .newBuilder[Unit, Unit]()
    .setType(MethodDescriptor.MethodType.UNARY)
    .setFullMethodName(fullMethodName)
    .setRequestMarshaller(marshaller)
    .setResponseMarshaller(marshaller)
    .build()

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
