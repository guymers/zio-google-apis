package zga.client

import com.google.auth.Credentials as GoogleAuthCredentials
import com.google.auth.RequestMetadataCallback
import com.google.auth.Retryable
import io.grpc.CallOptions
import io.grpc.Deadline
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.NettyServerBuilder
import zga.auth.Credentials
import zga.error.Error
import zio.ZIO
import zio.durationInt
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

object ClientCallsIntegrationTest extends ZIOSpecDefault {

  private val authorizationKey = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

  private val nameRouting = List(Routing.Parameter[String](request => List("name" -> request)))

  override val spec = suite("ClientCalls (integration)")(
    suite("call credentials") {
      val method = methodDescriptor(MethodDescriptor.MethodType.UNARY)

      test("sends call credentials and routing headers on a real call") {
        ZIO.scoped {
          for {
            (zchannel, receivedHeaders) <- localEchoChannel(method)
            creds = new Credentials(asyncCredentials { (_, _, cb) =>
              cb.onSuccess(Map("authorization" -> List("Bearer token").asJava).asJava)
            })
            options = Credentials.withCallCredentials(CallOptions.DEFAULT, creds.callCredentials)
            response <- ClientCalls.unary(zchannel, method, options, nameRouting, "request")
            headers = Option(receivedHeaders.get())
          } yield {
            assertTrue(response == "request") &&
            assertTrue(headers.flatMap(h => Option(h.get(authorizationKey))) == Some("Bearer token")) &&
            assertTrue(headers.flatMap(h => Option(h.get(Routing.RequestParamsKey))) == Some("name=request"))
          }
        }
      } ::
      test("fails with the deadline when call credentials take too long") {
        ZIO.scoped {
          for {
            (zchannel, _) <- localEchoChannel(method)
            // warm up the channel so the deadline is spent waiting on credentials, not connecting
            _ <- ClientCalls.unary(zchannel, method, CallOptions.DEFAULT, Nil, "warmup")
            (creds, started) <- hangingCredentials
            options = Credentials
              .withCallCredentials(CallOptions.DEFAULT, creds.callCredentials)
              .withDeadline(Deadline.after(200, TimeUnit.MILLISECONDS))
            exit <- ClientCalls.unary(zchannel, method, options, Nil, "request").exit
          } yield {
            assertErrorIs[Error.DeadlineExceeded](exit) &&
            assertTrue(started.isDone)
          }
        }
      } ::
      test("fails with the deadline when call credentials take too long in an uninterruptible region") {
        ZIO.scoped {
          for {
            (zchannel, _) <- localEchoChannel(method)
            _ <- ClientCalls.unary(zchannel, method, CallOptions.DEFAULT, Nil, "warmup")
            (creds, started) <- hangingCredentials
            options = Credentials
              .withCallCredentials(CallOptions.DEFAULT, creds.callCredentials)
              .withDeadline(Deadline.after(200, TimeUnit.MILLISECONDS))
            exit <- runUninterruptible {
              ClientCalls.unary(zchannel, method, options, Nil, "request")
            }
          } yield {
            assertErrorIs[Error.DeadlineExceeded](exit) &&
            assertTrue(started.isDone)
          }
        }
      } ::
      test("fails with the deadline without invoking call credentials when the deadline has already expired") {
        ZIO.scoped {
          for {
            (zchannel, _) <- localEchoChannel(method)
            invoked = new AtomicBoolean(false)
            creds = new Credentials(asyncCredentials { (_, _, cb) =>
              invoked.set(true)
              cb.onSuccess(Map("authorization" -> List("Bearer token").asJava).asJava)
            })
            options = Credentials
              .withCallCredentials(CallOptions.DEFAULT, creds.callCredentials)
              .withDeadline(Deadline.after(-1, TimeUnit.MILLISECONDS))
            exit <- ClientCalls.unary(zchannel, method, options, Nil, "request").exit
          } yield {
            assertErrorIs[Error.DeadlineExceeded](exit) &&
            assertTrue(!invoked.get())
          }
        }
      } ::
      test("cancels promptly when interrupted while waiting on call credentials") {
        ZIO.scoped {
          for {
            (zchannel, _) <- localEchoChannel(method)
            (creds, started) <- hangingCredentials
            options = Credentials.withCallCredentials(CallOptions.DEFAULT, creds.callCredentials)
            fiber <- ClientCalls.unary(zchannel, method, options, Nil, "request").fork
            _ <- ZIO.fromCompletionStage(started)
            exit <- fiber.interrupt
          } yield {
            assertTrue(exit.isInterrupted)
          }
        }
      } ::
      test("propagates retryable and non-retryable credential failures") {
        ZIO.scoped {
          for {
            (zchannel, _) <- localEchoChannel(method)
            retryable = new Credentials(asyncCredentials { (_, _, cb) =>
              cb.onFailure(new RuntimeException("temp") with Retryable {
                override def isRetryable = true
                override def getRetryCount = 1
              })
            })
            nonRetryable = new Credentials(asyncCredentials { (_, _, cb) =>
              cb.onFailure(new RuntimeException("bad creds"))
            })
            retryableExit <- ClientCalls
              .unary(zchannel, method, Credentials.withCallCredentials(CallOptions.DEFAULT, retryable.callCredentials), Nil, "request")
              .exit
            nonRetryableExit <- ClientCalls
              .unary(zchannel, method, Credentials.withCallCredentials(CallOptions.DEFAULT, nonRetryable.callCredentials), Nil, "request")
              .exit
          } yield {
            assertErrorIs[Error.Unavailable](retryableExit) &&
            assertErrorIs[Error.Unauthenticated](nonRetryableExit)
          }
        }
      } ::
      test("rejects a call when combined call credentials produce more than one authorization header") {
        ZIO.scoped {
          for {
            (zchannel, receivedHeaders) <- localEchoChannel(method)
            serviceCreds = new Credentials(asyncCredentials { (_, _, cb) =>
              cb.onSuccess(Map("authorization" -> List("Bearer service").asJava).asJava)
            })
            userCreds = new Credentials(asyncCredentials { (_, _, cb) =>
              cb.onSuccess(Map("authorization" -> List("Bearer user").asJava).asJava)
            })
            baseOptions = CallOptions.DEFAULT.withCallCredentials(serviceCreds.callCredentials)
            options = Credentials.withCallCredentials(baseOptions, userCreds.callCredentials)
            exit <- ClientCalls.unary(zchannel, method, options, Nil, "request").exit
          } yield {
            assertErrorIs[Error.Unauthenticated](exit) &&
            assertTrue(receivedHeaders.get() == null)
          }
        }
      } :: Nil
    },
  ) @@ TestAspect.timeout(15.seconds)

  private def localEchoChannel(method: MethodDescriptor[String, String]) = {
    val receivedHeaders = new AtomicReference[Metadata]()
    val handler = new ServerCallHandler[String, String] {
      override def startCall(call: ServerCall[String, String], headers: Metadata) = {
        receivedHeaders.set(headers)
        call.request(1)
        new ServerCall.Listener[String] {
          override def onMessage(message: String) = {
            call.sendHeaders(new Metadata)
            call.sendMessage(message)
            call.close(Status.OK, new Metadata)
          }
        }
      }
    }
    val service = ServerServiceDefinition.builder(method.getServiceName).addMethod(method, handler).build()
    for {
      server <- ZIO.acquireRelease(
        ZIO.attempt(NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0)).addService(service).build().start()),
      )(server => ZIO.attemptBlocking(server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)).ignore)
      zchannel <- ZChannel.create(NettyChannelBuilder.forAddress("127.0.0.1", server.getPort).usePlaintext())
    } yield (zchannel, receivedHeaders)
  }

  // Credentials whose callback never completes during the test; released in a
  // scope finalizer so `ZChannel.shutdown` does not wait for a pending applier.
  private def hangingCredentials = {
    val started = new CompletableFuture[Unit]()
    val pending = new AtomicReference[Option[List[RequestMetadataCallback]]](Some(Nil))
    val creds = new Credentials(asyncCredentials { (_, _, cb) =>
      val previous = pending.getAndUpdate(_.map(cb :: _))
      val _ = started.complete(())
      if (previous.isEmpty) {
        cb.onFailure(new RuntimeException("test cleanup"))
      }
    })
    ZIO
      .addFinalizer(ZIO.succeed {
        pending.getAndSet(None).foreach(_.foreach(_.onFailure(new RuntimeException("test cleanup"))))
      })
      .as((creds, started))
  }

  private def asyncCredentials(f: (URI, Executor, RequestMetadataCallback) => Unit) = new GoogleAuthCredentials {
    override def getAuthenticationType = "test"
    override def getRequestMetadata(uri: URI) = throw new AssertionError("blocking path should not be used")
    override def getRequestMetadata(uri: URI, executor: Executor, callback: RequestMetadataCallback): Unit = f(uri, executor, callback)
    override def hasRequestMetadata = true
    override def hasRequestMetadataOnly = true
    override def refresh() = ()
  }

  private lazy val marshaller = new MethodDescriptor.Marshaller[String] {
    override def stream(value: String) = new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8))
    override def parse(stream: InputStream) = new String(stream.readAllBytes(), StandardCharsets.UTF_8)
  }

  private def methodDescriptor(kind: MethodDescriptor.MethodType) =
    MethodDescriptor
      .newBuilder[String, String]()
      .setType(kind)
      .setFullMethodName("test.Service/Method")
      .setRequestMarshaller(marshaller)
      .setResponseMarshaller(marshaller)
      .build()
}
