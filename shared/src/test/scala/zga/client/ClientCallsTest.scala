package zga.client

import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.Deadline
import io.grpc.ForwardingClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import zga.error.Error
import zio.Chunk
import zio.Exit
import zio.Fiber
import zio.Promise
import zio.ZIO
import zio.durationInt
import zio.stream.ZStream
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object ClientCallsTest extends ZIOSpecDefault {
  import zga.client.FakeClientCall.RespondOn

  private val headerKey = Metadata.Key.of("test-header", Metadata.ASCII_STRING_MARSHALLER)

  private val nameRouting = List(Routing.Parameter[String](request => List("name" -> request)))

  override val spec = suite("ClientCalls")(
    suite("newCall") {
      val method = methodDescriptor(MethodDescriptor.MethodType.UNARY)

      test("cancels with an interruption message when its scope is interrupted") {
        val call = new FakeClientCall[String, String](Nil)
        for {
          acquired <- Promise.make[Nothing, Unit]
          fiber <- ZIO.scoped {
            ClientCalls.newCall(channel(call), method, CallOptions.DEFAULT) *>
              acquired.succeed(()) *>
              ZIO.never
          }.fork
          _ <- acquired.await
          _ <- fiber.interrupt
        } yield {
          assertTrue(call.cancelled == List("ZIO Interrupted"))
        }
      } ::
      test("cancels with a defect message when its scope dies") {
        val call = new FakeClientCall[String, String](Nil)
        for {
          exit <- ZIO.scoped {
            ClientCalls.newCall(channel(call), method, CallOptions.DEFAULT) *>
              ZIO.die(new RuntimeException("boom"))
          }.exit
        } yield {
          assertTrue(exit.isFailure) &&
          assertTrue(call.cancelled == List("ZIO Died"))
        }
      } :: Nil
    },
    suite("unary") {
      val method = methodDescriptor(MethodDescriptor.MethodType.UNARY)

      test("returns the response of a successful call") {
        val call = new FakeClientCall[String, String](List("response"))
        for {
          headers <- SafeMetadata.make
          _ <- headers.put(headerKey, "value")
          response <- ClientCalls.unary(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
        } yield {
          assertTrue(response == "response") &&
          assertTrue(call.sent == List("request")) &&
          assertTrue(call.requests == List(2)) &&
          assertTrue(call.halfCloseCalls == 1) &&
          assertTrue(call.startHeaders.exists(_.get(headerKey) == "value"))
        }
      } ::
      test("fails and cancels the call when more than one response is received") {
        val call = new FakeClientCall[String, String](List("first", "second", "third"))
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls.unary(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request").exit
        } yield {
          assertErrorIs[Error.Internal](exit) &&
          assertTrue(call.cancelled == List("ZIO Failure"))
        }
      } ::
      test("returns a protocol error received while sending the request") {
        val call = new FakeClientCall[String, String](List("first", "second"), respondOn = RespondOn.FirstSend)
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls.unary(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request").exit
        } yield {
          assertErrorIs[Error.Internal](exit) &&
          assertTrue(call.sent == List("request")) &&
          assertTrue(call.halfCloseCalls == 0)
        }
      } ::
      test("returns an early server error on start without sending the request") {
        val call = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.Start)
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls.unary(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request").exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit) &&
          assertTrue(call.sent.isEmpty) &&
          assertTrue(call.halfCloseCalls == 0)
        }
      } ::
      test("fails with the send error when sending fails before the call closes") {
        val inner = new FakeClientCall[String, String](List("response"))
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def sendMessage(message: String) = throw Status.ABORTED.withDescription("send failed").asRuntimeException()
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls.unary(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request").exit
        } yield {
          assertErrorIs[Error.Aborted](exit) &&
          assertTrue(inner.cancelled == List("ZIO Failure"))
        }
      } ::
      test("prefers the listener result when sending fails after the call has closed") {
        val inner = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.FirstSend)
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def sendMessage(message: String) = {
            super.sendMessage(message)
            throw Status.ABORTED.withDescription("send failed").asRuntimeException()
          }
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls.unary(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request").exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit)
        }
      } ::
      test("sets the routing header from the request") {
        val call = new FakeClientCall[String, String](List("response"))
        for {
          headers <- SafeMetadata.make
          _ <- ClientCalls.unary(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), nameRouting, "request")
        } yield {
          assertTrue(call.startHeaders.exists(_.get(Routing.RequestParamsKey) == "name=request"))
        }
      } ::
      test("fails with the deadline when fetching headers takes too long") {
        val call = new FakeClientCall[String, String](List("response"))
        val options = CallOptions.DEFAULT.withDeadline(Deadline.after(100, TimeUnit.MILLISECONDS))
        for {
          exit <- ClientCalls.unary(channel(call), method, options, ZIO.never, Nil, "request").exit
        } yield {
          assertErrorIs[Error.DeadlineExceeded](exit) &&
          assertTrue(call.startHeaders.isEmpty) &&
          assertTrue(call.cancelled.isEmpty)
        }
      } ::
      test("fails with the deadline without fetching headers when the deadline has already expired") {
        val call = new FakeClientCall[String, String](List("response"))
        val options = CallOptions.DEFAULT.withDeadline(Deadline.after(-1, TimeUnit.MILLISECONDS))
        for {
          fetched <- Promise.make[Nothing, Unit]
          headers = fetched.succeed(()) *> SafeMetadata.make
          exit <- ClientCalls.unary(channel(call), method, options, headers, Nil, "request").exit
          wasFetched <- fetched.isDone
        } yield {
          assertErrorIs[Error.DeadlineExceeded](exit) &&
          assertTrue(!wasFetched) &&
          assertTrue(call.startHeaders.isEmpty) &&
          assertTrue(call.cancelled.isEmpty)
        }
      } ::
      test("returns the response without waiting out the deadline when headers are fetched in time") {
        val call = new FakeClientCall[String, String](List("response"))
        val options = CallOptions.DEFAULT.withDeadline(Deadline.after(1, TimeUnit.MINUTES))
        for {
          headers <- SafeMetadata.make
          response <- ClientCalls.unary(channel(call), method, options, ZIO.succeed(headers), Nil, "request")
        } yield {
          assertTrue(response == "response")
        }
      } ::
      test("fails with the deadline when fetching headers takes too long in an uninterruptible region") {
        val call = new FakeClientCall[String, String](List("response"))
        val options = CallOptions.DEFAULT.withDeadline(Deadline.after(100, TimeUnit.MILLISECONDS))
        for {
          interrupted <- Promise.make[Nothing, Unit]
          headers = ZIO.never.onInterrupt(interrupted.succeed(()))
          exit <- runUninterruptible {
            ClientCalls.unary(channel(call), method, options, headers, Nil, "request")
          }
          _ <- interrupted.await
        } yield {
          assertErrorIs[Error.DeadlineExceeded](exit) &&
          assertTrue(call.startHeaders.isEmpty) &&
          assertTrue(call.cancelled.isEmpty)
        }
      } ::
      test("waits for the call to close when interrupted in an uninterruptible region") {
        val call = new ManualClientCall[String, String]
        for {
          headers <- SafeMetadata.make
          received <- Promise.make[Nothing, String]
          fiber <- ClientCalls
            .unary(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .flatMap(received.succeed)
            .uninterruptible
            .fork
          _ <- ZIO.fromCompletionStage(call.halfClosed)
          _ <- fiber.status.repeatUntil(_.isSuspended)
          interrupter <- fiber.interrupt.fork
          _ <- interrupter.status.repeatUntil(s => s.isSuspended || s == Fiber.Status.Done)
          cancelledWhileWaiting = call.cancelled.get()
          _ <- ZIO.succeed {
            call.listener.onHeaders(new Metadata)
            call.listener.onMessage("response")
            call.listener.onClose(Status.OK, new Metadata)
          }
          exit <- interrupter.join
          response <- received.poll.someOrFailException.flatten
        } yield {
          assertTrue(cancelledWhileWaiting.isEmpty) &&
          assertTrue(response == "response") &&
          assertTrue(call.cancelled.get() == List("ZIO Success")) &&
          assertTrue(exit.isInterrupted)
        }
      } :: Nil
    },
    suite("client streaming") {
      val method = methodDescriptor(MethodDescriptor.MethodType.CLIENT_STREAMING)

      test("waits for the call to be ready before sending") {
        val call = new FakeClientCall[String, String](List("response"), initiallyReady = false)
        for {
          headers <- SafeMetadata.make
          fiber <- ClientCalls
            .clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream("a", "b"))
            .fork
          _ <- ZIO.yieldNow.repeatUntil(_ => call.readyChecks > 0)
          sentBeforeReady = call.sent
          _ <- ZIO.succeed(call.makeReady())
          response <- fiber.join
        } yield {
          assertTrue(sentBeforeReady.isEmpty) &&
          assertTrue(call.sent == List("a", "b")) &&
          assertTrue(response == "response") &&
          assertTrue(call.halfCloseCalls == 1)
        }
      } ::
      test("returns an early server error without waiting for the requests to end") {
        val call = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.Start)
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream.never)
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit) &&
          assertTrue(call.requests.isEmpty) &&
          assertTrue(call.sent.isEmpty) &&
          assertTrue(call.halfCloseCalls == 0)
        }
      } ::
      test("prefers the listener result when sending fails after the call has closed") {
        val inner = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.FirstSend)
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def sendMessage(message: String) = {
            super.sendMessage(message)
            throw Status.ABORTED.withDescription("send failed").asRuntimeException()
          }
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream("a"))
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit)
        }
      } ::
      test("stops sending when the server closes the call in an uninterruptible region") {
        val call = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.Start, initiallyReady = false)
        for {
          released <- Promise.make[Nothing, Unit]
          req = ZStream("a", "b").ensuring(released.succeed(()))
          headers <- SafeMetadata.make
          exit <- runUninterruptible {
            ClientCalls.clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), nameRouting, req)
          }
          requestsReleased <- released.isDone
        } yield {
          assertErrorIs[Error.PermissionDenied](exit) &&
          assertTrue(call.sent.isEmpty) &&
          assertTrue(requestsReleased)
        }
      } ::
      test("does not pull another request once the server closes the call while sending") {
        val call = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.FirstSend)
        for {
          pulled <- Promise.make[Nothing, Unit]
          req = ZStream("a") ++ ZStream.fromZIO(pulled.succeed(()).as("b"))
          headers <- SafeMetadata.make
          // uninterruptible, so that sending has finished when the call returns
          exit <- runUninterruptible {
            ClientCalls.clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, req)
          }
          requestPulled <- pulled.isDone
        } yield {
          assertErrorIs[Error.PermissionDenied](exit) &&
          assertTrue(call.sent == List("a")) &&
          assertTrue(!requestPulled)
        }
      } ::
      test("cancels the call on a protocol error only once sending has stopped") {
        // the server does not close the call, as the third response is never requested
        val call = new FakeClientCall[String, String](List("first", "second", "third"), respondOn = RespondOn.Start)
        for {
          headers <- SafeMetadata.make
          exit <- runUninterruptible {
            ClientCalls.clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream.iterate(0)(_ + 1).map(_.toString))
          }
        } yield {
          assertErrorIs[Error.Internal](exit) &&
          assertTrue(call.cancelled == List("ZIO Failure")) &&
          assertTrue(call.rejectedCalls == 0)
        }
      } ::
      test("returns a protocol error received while sending a request") {
        val call = new FakeClientCall[String, String](List("first", "second"), respondOn = RespondOn.FirstSend)
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls.clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream("a", "b")).exit
        } yield {
          assertErrorIs[Error.Internal](exit) &&
          assertTrue(call.sent == List("a")) &&
          assertTrue(call.halfCloseCalls == 0)
        }
      } ::
      test("fails when the request stream fails") {
        val call = new FakeClientCall[String, String](List("response"))
        val req: ZStream[Any, Status, String] = ZStream.fail(Status.ABORTED.withDescription("request stream failed"))
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, req)
            .exit
        } yield {
          assertErrorIs[Error.Aborted](exit)
        }
      } ::
      test("fails when the request stream fails in an uninterruptible region") {
        val call = new FakeClientCall[String, String](List("response"))
        val req: ZStream[Any, Status, String] = ZStream.fail(Status.ABORTED.withDescription("request stream failed"))
        for {
          headers <- SafeMetadata.make
          exit <- runUninterruptible {
            ClientCalls.clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, req)
          }
        } yield {
          assertErrorIs[Error.Aborted](exit)
        }
      } ::
      test("sets the routing header from the first request") {
        val call = new FakeClientCall[String, String](List("response"))
        for {
          headers <- SafeMetadata.make
          _ <- ClientCalls.clientStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), nameRouting, ZStream("a", "b"))
        } yield {
          assertTrue(call.startHeaders.exists(_.get(Routing.RequestParamsKey) == "name=a")) &&
          assertTrue(call.sent == List("a", "b"))
        }
      } ::
      test("fails with the deadline when the first request does not arrive") {
        val call = new FakeClientCall[String, String](List("response"))
        val options = CallOptions.DEFAULT.withDeadline(Deadline.after(100, TimeUnit.MILLISECONDS))
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .clientStreaming(channel(call), method, options, ZIO.succeed(headers), nameRouting, ZStream.never)
            .exit
        } yield {
          assertErrorIs[Error.DeadlineExceeded](exit) &&
          assertTrue(call.startHeaders.isEmpty) &&
          assertTrue(call.cancelled.isEmpty)
        }
      } ::
      test("fails with the deadline when fetching headers takes too long") {
        val call = new FakeClientCall[String, String](List("response"))
        val options = CallOptions.DEFAULT.withDeadline(Deadline.after(100, TimeUnit.MILLISECONDS))
        for {
          exit <- ClientCalls
            .clientStreaming(channel(call), method, options, ZIO.never, Nil, ZStream("a"))
            .exit
        } yield {
          assertErrorIs[Error.DeadlineExceeded](exit) &&
          assertTrue(call.startHeaders.isEmpty) &&
          assertTrue(call.cancelled.isEmpty)
        }
      } :: Nil
    },
    suite("server streaming") {
      val method = methodDescriptor(MethodDescriptor.MethodType.SERVER_STREAMING)

      test("drains every response of a successful call") {
        val call = new FakeClientCall[String, String](List("first", "second", "third"))
        for {
          headers <- SafeMetadata.make
          values <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .runCollect
        } yield {
          assertTrue(values == Chunk("first", "second", "third")) &&
          assertTrue(call.sent == List("request")) &&
          assertTrue(call.halfCloseCalls == 1) &&
          // the response window stays at a single message
          assertTrue(call.requests.nonEmpty) &&
          assertTrue(call.requests.forall(_ == 1))
        }
      } ::
      test("cancels the call when the responses are only partially consumed") {
        val call = new FakeClientCall[String, String](List("first", "second", "third"))
        for {
          headers <- SafeMetadata.make
          values <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .take(1)
            .runCollect
        } yield {
          assertTrue(values == Chunk("first")) &&
          assertTrue(call.cancelled == List("ZIO Success"))
        }
      } ::
      test("cancels with a failure message when the call fails") {
        val call = new FakeClientCall[String, String](Nil, Status.INTERNAL.withDescription("boom"))
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .runCollect
            .exit
        } yield {
          assertTrue(exit.isFailure) &&
          assertTrue(call.cancelled == List("ZIO Failure"))
        }
      } ::
      test("returns an early server error on start without sending the request") {
        val call = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.Start)
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit) &&
          assertTrue(call.sent.isEmpty) &&
          assertTrue(call.halfCloseCalls == 0)
        }
      } ::
      test("fails with the send error when sending fails before the call closes") {
        val inner = new FakeClientCall[String, String](List("response"))
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def sendMessage(message: String) = throw Status.ABORTED.withDescription("send failed").asRuntimeException()
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.Aborted](exit) &&
          assertTrue(inner.cancelled == List("ZIO Failure"))
        }
      } ::
      test("prefers the listener result when sending fails after the call has closed") {
        val inner = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.FirstSend)
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def sendMessage(message: String) = {
            super.sendMessage(message)
            throw Status.ABORTED.withDescription("send failed").asRuntimeException()
          }
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit)
        }
      } ::
      test("does not request another response once the call has closed") {
        val inner = new FakeClientCall[String, String](List("first"), Status.PERMISSION_DENIED)
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def request(numMessages: Int) = {
            if (inner.requests.nonEmpty) {
              throw Status.ABORTED.withDescription("request after close").asRuntimeException()
            }
            super.request(numMessages)
          }
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit) &&
          assertTrue(inner.requests == List(1))
        }
      } ::
      test("prefers the listener result when requesting the next response fails after the call has closed") {
        val inner = new FakeClientCall[String, String](List("first", "second"), Status.PERMISSION_DENIED)
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def request(numMessages: Int) = {
            super.request(numMessages)
            if (inner.requests.length == 2) {
              throw Status.ABORTED.withDescription("request failed").asRuntimeException()
            }
          }
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit)
        }
      } ::
      test("sets the routing header from the request") {
        val call = new FakeClientCall[String, String](List("response"))
        for {
          headers <- SafeMetadata.make
          _ <- ClientCalls.serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), nameRouting, "request").runDrain
        } yield {
          assertTrue(call.startHeaders.exists(_.get(Routing.RequestParamsKey) == "name=request"))
        }
      } ::
      test("fails with the deadline when fetching headers takes too long") {
        val call = new FakeClientCall[String, String](List("response"))
        val options = CallOptions.DEFAULT.withDeadline(Deadline.after(100, TimeUnit.MILLISECONDS))
        for {
          exit <- ClientCalls
            .serverStreaming(channel(call), method, options, ZIO.never, Nil, "request")
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.DeadlineExceeded](exit) &&
          assertTrue(call.startHeaders.isEmpty) &&
          assertTrue(call.cancelled.isEmpty)
        }
      } ::
      test("waits for the call to close when interrupted in an uninterruptible region") {
        val call = new ManualClientCall[String, String]
        for {
          headers <- SafeMetadata.make
          received <- Promise.make[Nothing, Chunk[String]]
          fiber <- ClientCalls
            .serverStreaming(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, "request")
            .runCollect
            .flatMap(received.succeed)
            .uninterruptible
            .fork
          _ <- ZIO.fromCompletionStage(call.halfClosed)
          _ <- fiber.status.repeatUntil(_.isSuspended)
          interrupter <- fiber.interrupt.fork
          _ <- interrupter.status.repeatUntil(s => s.isSuspended || s == Fiber.Status.Done)
          cancelledWhileWaiting = call.cancelled.get()
          _ <- ZIO.succeed {
            call.listener.onMessage("response")
            call.listener.onClose(Status.OK, new Metadata)
          }
          exit <- interrupter.join
          responses <- received.poll.someOrFailException.flatten
        } yield {
          assertTrue(cancelledWhileWaiting.isEmpty) &&
          assertTrue(responses == Chunk("response")) &&
          assertTrue(call.cancelled.get() == List("ZIO Success")) &&
          assertTrue(exit.isInterrupted)
        }
      } :: Nil
    },
    suite("bidirectional") {
      val method = methodDescriptor(MethodDescriptor.MethodType.BIDI_STREAMING)

      test("ends when the requests complete and the responses drain") {
        val call = new FakeClientCall[String, String](List("first", "second"))
        for {
          headers <- SafeMetadata.make
          values <- ClientCalls
            .bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream("a", "b"))
            .runCollect
        } yield {
          assertTrue(values == Chunk("first", "second")) &&
          assertTrue(call.sent == List("a", "b")) &&
          assertTrue(call.halfCloseCalls == 1) &&
          assertTrue(call.requests.nonEmpty) &&
          assertTrue(call.requests.forall(_ == 1))
        }
      } ::
      test("ends when the server closes the call before the requests end") {
        val call = new FakeClientCall[String, String](List("first", "second"), respondOn = RespondOn.Start)
        for {
          headers <- SafeMetadata.make
          values <- ClientCalls
            .bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream.never)
            .runCollect
        } yield {
          assertTrue(values == Chunk("first", "second"))
        }
      } ::
      test("stops sending when the server closes the call in an uninterruptible region") {
        val call = new FakeClientCall[String, String](List("first", "second"), respondOn = RespondOn.Start, initiallyReady = false)
        for {
          released <- Promise.make[Nothing, Unit]
          req = ZStream("a", "b").ensuring(released.succeed(()))
          headers <- SafeMetadata.make
          exit <- runUninterruptible {
            ClientCalls.bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), nameRouting, req).runCollect
          }
          requestsReleased <- released.isDone
        } yield {
          assertTrue(exit == Exit.succeed(Chunk("first", "second"))) &&
          assertTrue(call.sent.isEmpty) &&
          assertTrue(requestsReleased)
        }
      } ::
      test("fails when the request stream fails") {
        val call = new FakeClientCall[String, String](Nil)
        val req: ZStream[Any, Status, String] = ZStream.fail(Status.ABORTED.withDescription("request stream failed"))
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, req)
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.Aborted](exit)
        }
      } ::
      test("fails when the request stream fails in an uninterruptible region") {
        val call = new FakeClientCall[String, String](Nil)
        val req: ZStream[Any, Status, String] = ZStream.fail(Status.ABORTED.withDescription("request stream failed"))
        for {
          headers <- SafeMetadata.make
          exit <- runUninterruptible {
            ClientCalls.bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, req).runCollect
          }
        } yield {
          assertErrorIs[Error.Aborted](exit)
        }
      } ::
      test("stops sending when the responses are no longer consumed in an uninterruptible region") {
        val call = new FakeClientCall[String, String](List.tabulate(10)(i => s"response-$i"), respondOn = RespondOn.Start)
        val req = ZStream.iterate(0)(_ + 1).map(_.toString)
        for {
          headers <- SafeMetadata.make
          exit <- runUninterruptible {
            ClientCalls.bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, req).take(1).runCollect
          }
        } yield {
          assertTrue(exit == Exit.succeed(Chunk("response-0"))) &&
          assertTrue(call.cancelled == List("ZIO Success"))
        }
      } ::
      test("does not interrupt pulling a request when the responses are no longer consumed in an uninterruptible region") {
        val call = new FakeClientCall[String, String](List.tabulate(10)(i => s"response-$i"), respondOn = RespondOn.Start)
        for {
          pulled <- Promise.make[Nothing, Unit]
          req = ZStream.fromZIO(ZIO.sleep(300.millis) *> pulled.succeed(()).as("a"))
          headers <- SafeMetadata.make
          exit <- runUninterruptible {
            ClientCalls.bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, req).take(1).runCollect
          }
          requestPulled <- pulled.isDone
        } yield {
          assertTrue(exit == Exit.succeed(Chunk("response-0"))) &&
          assertTrue(requestPulled) &&
          assertTrue(call.sent.isEmpty)
        }
      } ::
      test("sets the routing header from the first request") {
        val call = new FakeClientCall[String, String](List("response"))
        for {
          headers <- SafeMetadata.make
          _ <- ClientCalls.bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), nameRouting, ZStream("a", "b")).runDrain
        } yield {
          assertTrue(call.startHeaders.exists(_.get(Routing.RequestParamsKey) == "name=a")) &&
          assertTrue(call.sent == List("a", "b"))
        }
      } ::
      test("returns an early server error on start without requesting responses") {
        val call = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.Start)
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream.never)
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit) &&
          assertTrue(call.requests.isEmpty) &&
          assertTrue(call.sent.isEmpty) &&
          assertTrue(call.halfCloseCalls == 0)
        }
      } ::
      test("prefers the listener result when sending fails after the call has closed") {
        val inner = new FakeClientCall[String, String](Nil, Status.PERMISSION_DENIED, respondOn = RespondOn.FirstSend)
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def sendMessage(message: String) = {
            super.sendMessage(message)
            throw Status.ABORTED.withDescription("send failed").asRuntimeException()
          }
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream("a"))
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit)
        }
      } ::
      test("does not request another response once the call has closed") {
        val inner = new FakeClientCall[String, String](List("first"), Status.PERMISSION_DENIED)
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def request(numMessages: Int) = {
            if (inner.requests.nonEmpty) {
              throw Status.ABORTED.withDescription("request after close").asRuntimeException()
            }
            super.request(numMessages)
          }
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream("a"))
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit) &&
          assertTrue(inner.requests == List(1))
        }
      } ::
      test("prefers the listener result when requesting the next response fails after the call has closed") {
        val inner = new FakeClientCall[String, String](List("first", "second"), Status.PERMISSION_DENIED)
        val call = new ForwardingClientCall.SimpleForwardingClientCall[String, String](inner) {
          override def request(numMessages: Int) = {
            super.request(numMessages)
            if (inner.requests.length == 2) {
              throw Status.ABORTED.withDescription("request failed").asRuntimeException()
            }
          }
        }
        for {
          headers <- SafeMetadata.make
          exit <- ClientCalls
            .bidirectional(channel(call), method, CallOptions.DEFAULT, ZIO.succeed(headers), Nil, ZStream("a"))
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.PermissionDenied](exit)
        }
      } ::
      test("fails with the deadline when fetching headers takes too long") {
        val call = new FakeClientCall[String, String](List("response"))
        val options = CallOptions.DEFAULT.withDeadline(Deadline.after(100, TimeUnit.MILLISECONDS))
        for {
          exit <- ClientCalls
            .bidirectional(channel(call), method, options, ZIO.never, Nil, ZStream("a"))
            .runCollect
            .exit
        } yield {
          assertErrorIs[Error.DeadlineExceeded](exit) &&
          assertTrue(call.startHeaders.isEmpty) &&
          assertTrue(call.cancelled.isEmpty)
        }
      } :: Nil
    },
  ) @@ TestAspect.timeout(15.seconds)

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

  private def channel(call: ClientCall[?, ?]) = new ZChannel(new FakeManagedChannel(call), Nil)

  private final class FakeManagedChannel(call: ClientCall[?, ?]) extends ManagedChannel {
    override def newCall[ReqT, RespT](method: MethodDescriptor[ReqT, RespT], options: CallOptions) = call.asInstanceOf[ClientCall[ReqT, RespT]]
    override def authority() = "test"
    override def shutdown() = this
    override def shutdownNow() = this
    override def isShutdown = false
    override def isTerminated = false
    override def awaitTermination(timeout: Long, unit: TimeUnit) = true
  }

  private final class ManualClientCall[Req, Res] extends ClientCall[Req, Res] {
    private val listenerRef = new AtomicReference[ClientCall.Listener[Res]]()
    val halfClosed = new CompletableFuture[Unit]()
    val cancelled = new AtomicReference[List[String]](Nil)

    def listener: ClientCall.Listener[Res] = listenerRef.get()

    override def start(responseListener: ClientCall.Listener[Res], headers: Metadata) = listenerRef.set(responseListener)
    override def request(numMessages: Int) = ()
    override def cancel(message: String, cause: Throwable) = {
      val _ = cancelled.updateAndGet(message :: _)
    }
    override def halfClose() = {
      val _ = halfClosed.complete(())
    }
    override def sendMessage(message: Req) = ()
  }
}
